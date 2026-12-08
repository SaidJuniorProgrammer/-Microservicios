import logging
import os


def env(key: str, default: str) -> str:
    return os.getenv(key) or default


DB = dict(
    host=env("DB_HOST", "localhost"),
    port=int(env("DB_PORT", "5432")),
    dbname=env("DB_NAME", "pagos_db"),
    user=env("DB_USER", "postgres"),
    password=env("DB_PASSWORD", "postgres_password"),
)

RABBIT = dict(
    host=env("RABBITMQ_HOST", "localhost"),
    port=int(env("RABBITMQ_PORT", "5672")),
    user=env("RABBITMQ_USER", "guest"),
    password=env("RABBITMQ_PASSWORD", "guest"),
)

EXCHANGE = "ecommerce.events"
QUEUE = "pagos.solicitudes"
RETRY_QUEUE = QUEUE + ".retry"
DLQ = QUEUE + ".dlq"
BINDINGS = ("pago.solicitado", "pago.reembolso.solicitado")
MAX_RETRIES = 3
RETRY_DELAY_MS = 3000


def setup_logging(component: str) -> logging.Logger:
    logging.basicConfig(
        level=logging.INFO,
        format=f"%(asctime)s [servicio-pagos/{component}] %(levelname)s %(message)s",
    )
    logging.getLogger("pika").setLevel(logging.CRITICAL)
    return logging.getLogger("pagos")
