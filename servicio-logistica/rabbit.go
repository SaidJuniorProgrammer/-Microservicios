package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"time"

	amqp "github.com/rabbitmq/amqp091-go"
)

const (
	exchangeName = "ecommerce.events"
	queueName    = "logistica.envios"
	retryQueue   = queueName + ".retry"
	dlqName      = queueName + ".dlq"
	maxRetries   = 3
	retryDelayMs = 3000
	headerRetry  = "x-retry-count"
)

// envelope es el sobre comun de todos los mensajes de negocio (ver contratos/eventos.md).
type envelope struct {
	EventID       string          `json:"eventId"`
	EventType     string          `json:"eventType"`
	OccurredAt    string          `json:"occurredAt"`
	CorrelationID string          `json:"correlationId"`
	Source        string          `json:"source"`
	Payload       json.RawMessage `json:"payload"`
}

// permanentError: el mensaje nunca podra procesarse (contrato invalido) -> DLQ directa.
type permanentError struct{ reason string }

func (e permanentError) Error() string { return e.reason }

type publisher struct {
	ch      *amqp.Channel
	returns chan amqp.Return
}

// publish publica un mensaje persistente con mandatory=true y espera la confirmacion
// del broker (publisher confirm). Un nack, un timeout o un mensaje no enrutable se
// devuelven como error explicito: el llamador decide si reintenta.
func (p *publisher) publish(ctx context.Context, exchange, key string, body []byte, msgID, corrID string, headers amqp.Table) error {
	dc, err := p.ch.PublishWithDeferredConfirmWithContext(ctx, exchange, key, true, false, amqp.Publishing{
		ContentType:   "application/json",
		DeliveryMode:  amqp.Persistent,
		MessageId:     msgID,
		CorrelationId: corrID,
		Timestamp:     time.Now().UTC(),
		Headers:       headers,
		Body:          body,
	})
	if err != nil {
		return fmt.Errorf("publicando en %s/%s: %w", exchange, key, err)
	}
	cctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	acked, err := dc.WaitContext(cctx)
	if err != nil {
		return fmt.Errorf("sin confirmacion del broker: %w", err)
	}
	if !acked {
		return errors.New("el broker rechazo la publicacion (nack)")
	}
	select {
	case r := <-p.returns:
		return fmt.Errorf("mensaje no enrutable (%d %s) rk=%s", r.ReplyCode, r.ReplyText, r.RoutingKey)
	default:
	}
	return nil
}

func declareTopology(ch *amqp.Channel) error {
	if err := ch.ExchangeDeclare(exchangeName, "topic", true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(dlqName, true, false, false, false, nil); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(retryQueue, true, false, false, false, amqp.Table{
		"x-message-ttl":             int32(retryDelayMs),
		"x-dead-letter-exchange":    "",
		"x-dead-letter-routing-key": queueName,
	}); err != nil {
		return err
	}
	if _, err := ch.QueueDeclare(queueName, true, false, false, false, amqp.Table{
		"x-dead-letter-exchange":    "",
		"x-dead-letter-routing-key": dlqName,
	}); err != nil {
		return err
	}
	return ch.QueueBind(queueName, "envio.solicitado", exchangeName, false, nil)
}

// runConsumer mantiene el consumidor activo y se reconecta si el broker cae.
func runConsumer(ctx context.Context, url string, db dbPool) {
	for ctx.Err() == nil {
		err := consumeOnce(ctx, url, db)
		if ctx.Err() != nil {
			return
		}
		log.Printf("consumidor RabbitMQ desconectado (%v); reintentando en 3 s", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(3 * time.Second):
		}
	}
}

func consumeOnce(ctx context.Context, url string, db dbPool) error {
	conn, err := amqp.Dial(url)
	if err != nil {
		return err
	}
	defer conn.Close()
	ch, err := conn.Channel()
	if err != nil {
		return err
	}
	if err := declareTopology(ch); err != nil {
		return fmt.Errorf("declarando topologia: %w", err)
	}
	if err := ch.Confirm(false); err != nil {
		return err
	}
	if err := ch.Qos(1, 0, false); err != nil {
		return err
	}
	pub := &publisher{ch: ch, returns: ch.NotifyReturn(make(chan amqp.Return, 16))}
	deliveries, err := ch.Consume(queueName, "servicio-logistica", false, false, false, false, nil)
	if err != nil {
		return err
	}
	closed := conn.NotifyClose(make(chan *amqp.Error, 1))
	log.Printf("consumidor RabbitMQ activo en la cola %s (exchange %s, rk envio.solicitado)", queueName, exchangeName)

	for {
		select {
		case <-ctx.Done():
			return nil
		case e := <-closed:
			return fmt.Errorf("conexion cerrada: %v", e)
		case d, ok := <-deliveries:
			if !ok {
				return errors.New("canal de entregas cerrado")
			}
			if err := handleDelivery(ctx, pub, db, d); err != nil {
				return err
			}
		}
	}
}

func retryCount(h amqp.Table) int {
	switch v := h[headerRetry].(type) {
	case int:
		return v
	case int16:
		return int(v)
	case int32:
		return int(v)
	case int64:
		return int(v)
	}
	return 0
}

// handleDelivery procesa una entrega. El ACK se envia SOLO despues de confirmar el
// efecto persistente (commit en PostgreSQL) y la publicacion de la respuesta.
func handleDelivery(ctx context.Context, pub *publisher, db dbPool, d amqp.Delivery) error {
	var env envelope
	if err := json.Unmarshal(d.Body, &env); err != nil {
		return sendToDLQ(ctx, pub, d, "", permanentError{"JSON invalido: " + err.Error()})
	}
	tag := fmt.Sprintf("correlationId=%s eventId=%s eventType=%s", env.CorrelationID, env.EventID, env.EventType)
	intento := retryCount(d.Headers) + 1
	log.Printf("%s RECIBIDO de %s (intento %d)", tag, queueName, intento)

	cmd, err := validarEnvioSolicitado(env)
	if err != nil {
		return sendToDLQ(ctx, pub, d, tag, err)
	}

	resp, duplicado, err := procesarEnvioSolicitado(ctx, db, env, cmd)
	if err != nil {
		return scheduleRetry(ctx, pub, d, tag, err)
	}
	if duplicado {
		log.Printf("%s DUPLICADO: el envio del pedido %s ya fue procesado; no se repite el efecto, se reenvia la respuesta %s (%s)",
			tag, cmd.NumeroPedido, resp.EventID, resp.EventType)
	}

	body, _ := json.Marshal(resp)
	rk := map[string]string{"EnvioProgramado": "envio.programado", "EnvioFallido": "envio.fallido"}[resp.EventType]
	if err := pub.publish(ctx, exchangeName, rk, body, resp.EventID, resp.CorrelationID, nil); err != nil {
		// El efecto ya esta guardado: al reprocesar, la idempotencia reenviara la misma respuesta.
		return scheduleRetry(ctx, pub, d, tag, fmt.Errorf("publicando respuesta: %w", err))
	}
	log.Printf("%s PUBLICADO %s eventId=%s rk=%s (confirmado por el broker)", tag, resp.EventType, resp.EventID, rk)
	return d.Ack(false)
}

func scheduleRetry(ctx context.Context, pub *publisher, d amqp.Delivery, tag string, cause error) error {
	n := retryCount(d.Headers)
	if n >= maxRetries {
		return sendToDLQ(ctx, pub, d, tag, fmt.Errorf("reintentos agotados (%d): %w", n, cause))
	}
	headers := amqp.Table{headerRetry: int32(n + 1), "x-last-error": cause.Error()}
	if err := pub.publish(ctx, "", retryQueue, d.Body, d.MessageId, d.CorrelationId, headers); err != nil {
		log.Printf("%s no se pudo programar el reintento (%v); el mensaje se devuelve a la cola", tag, err)
		_ = d.Nack(false, true)
		return err
	}
	log.Printf("%s ERROR TRANSITORIO: %v -> reintento %d/%d en %d ms (cola %s)", tag, cause, n+1, maxRetries, retryDelayMs, retryQueue)
	return d.Ack(false)
}

func sendToDLQ(ctx context.Context, pub *publisher, d amqp.Delivery, tag string, cause error) error {
	headers := amqp.Table{headerRetry: int32(retryCount(d.Headers)), "x-error-reason": cause.Error(), "x-original-queue": queueName}
	if err := pub.publish(ctx, "", dlqName, d.Body, d.MessageId, d.CorrelationId, headers); err != nil {
		// Respaldo: nack sin reencolar -> la cola lo envia a la DLQ por x-dead-letter-routing-key.
		log.Printf("%s no se pudo publicar en DLQ (%v); nack(requeue=false)", tag, err)
		return d.Nack(false, false)
	}
	log.Printf("%s ENVIADO A DLQ %s: %v", tag, dlqName, cause)
	return d.Ack(false)
}
