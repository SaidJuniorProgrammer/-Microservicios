"""Consumidor RabbitMQ de servicio-pagos (cola pagos.solicitudes).

* Colas durables, mensajes persistentes, publisher confirms y mandatory=True.
* ACK solo despues del commit en PostgreSQL y de la publicacion confirmada de la respuesta.
* Error transitorio -> reintento diferido en pagos.solicitudes.retry (TTL 3 s), maximo 3.
* Error permanente o reintentos agotados -> pagos.solicitudes.dlq. Sin bucles de reencolado.
"""
import json
import time

import pika
import psycopg
from pika.exceptions import AMQPError, NackError, UnroutableError

from . import db
from .config import (BINDINGS, DLQ, EXCHANGE, MAX_RETRIES, QUEUE, RABBIT, RETRY_DELAY_MS,
                     RETRY_QUEUE, setup_logging)
from .pagos import ROUTING_KEYS, PermanentError, TransientError, dumps, procesar

log = setup_logging("worker")


def declarar_topologia(ch) -> None:
    ch.exchange_declare(EXCHANGE, exchange_type="topic", durable=True)
    ch.queue_declare(DLQ, durable=True)
    ch.queue_declare(RETRY_QUEUE, durable=True, arguments={
        "x-message-ttl": RETRY_DELAY_MS,
        "x-dead-letter-exchange": "",
        "x-dead-letter-routing-key": QUEUE,
    })
    ch.queue_declare(QUEUE, durable=True, arguments={
        "x-dead-letter-exchange": "",
        "x-dead-letter-routing-key": DLQ,
    })
    for rk in BINDINGS:
        ch.queue_bind(QUEUE, EXCHANGE, routing_key=rk)


def publicar(ch, exchange: str, rk: str, body: bytes, message_id: str | None,
             correlation_id: str | None, headers: dict | None = None) -> None:
    """Publica con confirmacion. Lanza NackError / UnroutableError si el broker no lo acepta."""
    ch.basic_publish(
        exchange=exchange, routing_key=rk, body=body, mandatory=True,
        properties=pika.BasicProperties(
            content_type="application/json", delivery_mode=2,
            message_id=message_id, correlation_id=correlation_id,
            timestamp=int(time.time()), headers=headers,
        ),
    )


def reintentos(props) -> int:
    return int((props.headers or {}).get("x-retry-count", 0))


class Consumidor:
    def __init__(self, ch, conn: psycopg.Connection):
        self.ch = ch
        self.conn = conn

    def on_message(self, ch, method, props, body: bytes) -> None:
        tag = "correlationId=? eventId=?"
        try:
            env = json.loads(body)
            if isinstance(env, dict):
                tag = f"correlationId={env.get('correlationId')} eventId={env.get('eventId')} eventType={env.get('eventType')}"
            log.info("%s RECIBIDO de %s (intento %d)", tag, QUEUE, reintentos(props) + 1)
            respuesta, duplicado = procesar(self.conn, env)
        except (json.JSONDecodeError, UnicodeDecodeError) as e:
            return self.a_dlq(method, props, body, tag, f"JSON invalido: {e}")
        except PermanentError as e:
            return self.a_dlq(method, props, body, tag, str(e))
        except (TransientError, psycopg.Error) as e:
            if isinstance(e, psycopg.OperationalError) or self.conn.closed:
                self.reconectar_bd()
            return self.reintentar(method, props, body, tag, str(e))

        if duplicado:
            log.info("%s DUPLICADO: efecto ya aplicado, no se repite; se reenvia la respuesta %s (%s)",
                     tag, respuesta["eventId"], respuesta["eventType"])
        rk = ROUTING_KEYS[respuesta["eventType"]]
        try:
            publicar(ch, EXCHANGE, rk, dumps(respuesta), respuesta["eventId"], respuesta["correlationId"])
        except (NackError, UnroutableError) as e:
            # El efecto ya esta guardado: al reprocesar, la idempotencia reenviara la misma respuesta.
            return self.reintentar(method, props, body, tag, f"publicacion de respuesta fallida: {e!r}")
        log.info("%s PUBLICADO %s eventId=%s rk=%s (confirmado por el broker)",
                 tag, respuesta["eventType"], respuesta["eventId"], rk)
        ch.basic_ack(method.delivery_tag)

    def reintentar(self, method, props, body, tag, causa: str) -> None:
        n = reintentos(props)
        if n >= MAX_RETRIES:
            return self.a_dlq(method, props, body, tag, f"reintentos agotados ({n}): {causa}")
        try:
            publicar(self.ch, "", RETRY_QUEUE, body, props.message_id, props.correlation_id,
                     {"x-retry-count": n + 1, "x-last-error": causa[:250]})
        except (NackError, UnroutableError) as e:
            log.error("%s no se pudo programar el reintento (%r); se devuelve a la cola", tag, e)
            self.ch.basic_nack(method.delivery_tag, requeue=True)
            return
        log.warning("%s ERROR TRANSITORIO: %s -> reintento %d/%d en %d ms (cola %s)",
                    tag, causa, n + 1, MAX_RETRIES, RETRY_DELAY_MS, RETRY_QUEUE)
        self.ch.basic_ack(method.delivery_tag)

    def a_dlq(self, method, props, body, tag, causa: str) -> None:
        try:
            publicar(self.ch, "", DLQ, body, props.message_id, props.correlation_id,
                     {"x-retry-count": reintentos(props), "x-error-reason": causa[:250], "x-original-queue": QUEUE})
        except (NackError, UnroutableError) as e:
            log.error("%s no se pudo publicar en DLQ (%r); nack(requeue=False)", tag, e)
            self.ch.basic_nack(method.delivery_tag, requeue=False)
            return
        log.error("%s ENVIADO A DLQ %s: %s", tag, DLQ, causa)
        self.ch.basic_ack(method.delivery_tag)

    def reconectar_bd(self) -> None:
        try:
            self.conn.close()
        except Exception:
            pass
        try:
            self.conn = psycopg.connect(db.conninfo(), autocommit=True)
        except psycopg.OperationalError as e:
            log.error("PostgreSQL sigue sin responder: %s", e)


def main() -> None:
    db.ensure_database()
    consumidor = Consumidor(None, psycopg.connect(db.conninfo(), autocommit=True))
    params = pika.ConnectionParameters(
        host=RABBIT["host"], port=RABBIT["port"],
        credentials=pika.PlainCredentials(RABBIT["user"], RABBIT["password"]),
        heartbeat=30, blocked_connection_timeout=30,
    )
    while True:
        try:
            connection = pika.BlockingConnection(params)
            ch = connection.channel()
            declarar_topologia(ch)
            ch.confirm_delivery()
            ch.basic_qos(prefetch_count=1)
            consumidor.ch = ch
            ch.basic_consume(QUEUE, consumidor.on_message, auto_ack=False, consumer_tag="servicio-pagos-worker")
            log.info("consumidor activo en la cola %s (bindings %s)", QUEUE, ", ".join(BINDINGS))
            ch.start_consuming()
        except (AMQPError, OSError) as e:
            # OSError cubre socket.gaierror: con el contenedor rabbitmq detenido su nombre DNS no resuelve
            log.warning("RabbitMQ no disponible (%r); reintentando en 3 s", e)
            time.sleep(3)
        if consumidor.conn.closed:
            consumidor.reconectar_bd()


if __name__ == "__main__":
    main()
