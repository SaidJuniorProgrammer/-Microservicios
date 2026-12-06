"""Persistencia de servicio-pagos (autoridad de pagos_db).

Tablas propias: billeteras, pagos, movimientos_billetera, mensajes_procesados,
fallos_simulados. Ningun otro servicio escribe en ellas.
"""
import logging
import time

import psycopg
from psycopg import sql

from .config import DB

log = logging.getLogger("pagos")

SCHEMA = """
CREATE TABLE IF NOT EXISTS billeteras (
    cliente          TEXT PRIMARY KEY,
    titular          TEXT        NOT NULL,
    saldo_centavos   BIGINT      NOT NULL CHECK (saldo_centavos >= 0),
    estado           TEXT        NOT NULL DEFAULT 'ACTIVA',   -- ACTIVA | BLOQUEADA
    actualizado_en   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS pagos (
    id                TEXT PRIMARY KEY,
    numero_pedido     TEXT        NOT NULL UNIQUE,
    cliente           TEXT        NOT NULL,
    monto_centavos    BIGINT      NOT NULL,
    estado            TEXT        NOT NULL,                   -- APROBADO | RECHAZADO | REEMBOLSADO
    motivo            TEXT,
    evento_respuesta  JSONB       NOT NULL,                   -- PagoAprobado / PagoRechazado emitido
    evento_reembolso  JSONB,                                  -- PagoReembolsado emitido
    creado_en         TIMESTAMPTZ NOT NULL DEFAULT now(),
    actualizado_en    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS movimientos_billetera (
    id              BIGSERIAL PRIMARY KEY,
    cliente         TEXT        NOT NULL,
    numero_pedido   TEXT        NOT NULL,
    tipo            TEXT        NOT NULL,                     -- DEBITO | REEMBOLSO
    monto_centavos  BIGINT      NOT NULL,
    event_id        TEXT        NOT NULL,
    creado_en       TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (numero_pedido, tipo)
);
CREATE TABLE IF NOT EXISTS mensajes_procesados (
    event_id        TEXT PRIMARY KEY,
    event_type      TEXT        NOT NULL,
    correlation_id  TEXT        NOT NULL,
    occurred_at     TIMESTAMPTZ,
    payload         JSONB,
    procesado_en    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS fallos_simulados (
    id                       INT PRIMARY KEY CHECK (id = 1),
    transitorios_pendientes  INT NOT NULL DEFAULT 0
);
INSERT INTO fallos_simulados (id, transitorios_pendientes) VALUES (1, 0) ON CONFLICT (id) DO NOTHING;
INSERT INTO billeteras (cliente, titular, saldo_centavos, estado) VALUES
    ('cliente-001',       'Cliente Frecuente 001', 500000, 'ACTIVA'),
    ('cliente-002',       'Cliente Frecuente 002', 300000, 'ACTIVA'),
    ('cliente-sin-saldo', 'Cliente Saldo Bajo',      2000, 'ACTIVA'),
    ('cliente-bloqueado', 'Cliente Bloqueado',      90000, 'BLOQUEADA')
ON CONFLICT (cliente) DO NOTHING;
"""


def conninfo(dbname: str | None = None) -> str:
    c = dict(DB)
    if dbname:
        c["dbname"] = dbname
    return psycopg.conninfo.make_conninfo(**c)


def ensure_database() -> None:
    """Crea pagos_db si no existe y aplica el esquema (idempotente)."""
    for intento in range(30):
        try:
            with psycopg.connect(conninfo("postgres"), autocommit=True) as conn:
                existe = conn.execute(
                    "SELECT 1 FROM pg_database WHERE datname = %s", (DB["dbname"],)
                ).fetchone()
                if not existe:
                    conn.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(DB["dbname"])))
                    log.info("base de datos %s creada", DB["dbname"])
            with psycopg.connect(conninfo()) as conn:
                conn.execute(SCHEMA)
            log.info("base de datos %s lista", DB["dbname"])
            return
        except (psycopg.OperationalError, psycopg.errors.UniqueViolation) as e:
            log.warning("esperando a PostgreSQL (%s)...", e)
            time.sleep(2)
    raise RuntimeError("PostgreSQL no disponible")
