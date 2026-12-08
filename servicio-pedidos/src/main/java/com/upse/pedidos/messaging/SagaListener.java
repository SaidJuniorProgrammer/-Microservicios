package com.upse.pedidos.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.upse.pedidos.saga.SagaExceptions.MensajePermanenteException;
import com.upse.pedidos.saga.SagaOrquestador;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.io.IOException;

import static com.upse.pedidos.messaging.Mensajeria.*;

/**
 * Consumidor de respuestas de la Saga (cola pedidos.saga), con ACK manual:
 * el ACK se envia despues de que la transaccion local (transicion + outbox +
 * registro de idempotencia) se confirmo en PostgreSQL.
 */
@Component
public class SagaListener {

    private static final Logger log = LoggerFactory.getLogger(SagaListener.class);

    private final SagaOrquestador orquestador;
    private final PublicadorConfirmado publicador;
    private final ObjectMapper mapper;

    public SagaListener(SagaOrquestador orquestador, PublicadorConfirmado publicador, ObjectMapper mapper) {
        this.orquestador = orquestador;
        this.publicador = publicador;
        this.mapper = mapper;
    }

    @RabbitListener(queues = COLA_SAGA, id = "saga-listener")
    public void onMessage(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        int intento = reintentos(message) + 1;
        String traza = "eventId=" + message.getMessageProperties().getMessageId();
        try {
            JsonNode env = mapper.readTree(message.getBody());
            traza = "correlationId=" + env.path("correlationId").asText() + " eventId=" + env.path("eventId").asText()
                    + " eventType=" + env.path("eventType").asText();
            log.info("[SAGA] {} RECIBIDO de {} (intento {})", traza, COLA_SAGA, intento);
            boolean aplicado = orquestador.procesarRespuesta(env);
            if (!aplicado) {
                log.info("[SAGA] {} DUPLICADO: eventId ya procesado; no se repite la transicion", traza);
            }
            channel.basicAck(tag, false);
        } catch (MensajePermanenteException | com.fasterxml.jackson.core.JsonProcessingException e) {
            aDlq(message, channel, tag, traza, "error permanente: " + e.getMessage());
        } catch (Exception e) {
            reintentar(message, channel, tag, traza, e);
        }
    }

    private void reintentar(Message m, Channel channel, long tag, String traza, Exception causa) throws IOException {
        int n = reintentos(m);
        if (n >= MAX_REINTENTOS) {
            aDlq(m, channel, tag, traza, "reintentos agotados (" + n + "): " + causa.getMessage());
            return;
        }
        try {
            Message copia = MessageBuilder.fromMessage(m)
                    .setHeader(HEADER_REINTENTOS, n + 1)
                    .setHeader("x-last-error", recortar(causa.getMessage()))
                    .build();
            publicador.publicar("", COLA_SAGA_RETRY, copia);
            log.warn("[SAGA] {} ERROR TRANSITORIO: {} -> reintento {}/{} en {} ms (cola {})",
                    traza, causa.getMessage(), n + 1, MAX_REINTENTOS, RETRASO_REINTENTO_MS, COLA_SAGA_RETRY);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            log.error("[SAGA] {} no se pudo programar el reintento ({}); se devuelve a la cola", traza, e.getMessage());
            channel.basicNack(tag, false, true);
        }
    }

    private void aDlq(Message m, Channel channel, long tag, String traza, String causa) throws IOException {
        try {
            Message copia = MessageBuilder.fromMessage(m)
                    .setHeader("x-error-reason", recortar(causa))
                    .setHeader("x-original-queue", COLA_SAGA)
                    .build();
            publicador.publicar("", COLA_SAGA_DLQ, copia);
            log.error("[SAGA] {} ENVIADO A DLQ {}: {}", traza, COLA_SAGA_DLQ, causa);
            channel.basicAck(tag, false);
        } catch (Exception e) {
            log.error("[SAGA] {} no se pudo publicar en DLQ ({}); nack sin reencolar", traza, e.getMessage());
            channel.basicNack(tag, false, false);
        }
    }

    private static int reintentos(Message m) {
        Object v = m.getMessageProperties().getHeaders().get(HEADER_REINTENTOS);
        return v instanceof Number num ? num.intValue() : 0;
    }

    private static String recortar(String s) {
        return s == null ? "" : s.substring(0, Math.min(s.length(), 250));
    }
}
