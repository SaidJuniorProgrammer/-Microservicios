"""API REST de servicio-pagos (Servicio B - Python / FastAPI).

Endpoint usado por servicio-pedidos (Java) en el flujo real:
    GET /api/pagos/billeteras/{cliente}
Validacion sincrona previa a crear el pedido: el cliente debe tener una billetera
ACTIVA. El cobro en si es ASINCRONO (comando PagoSolicitado por RabbitMQ).
"""
from contextlib import asynccontextmanager

from fastapi import FastAPI, HTTPException
from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool
from pydantic import BaseModel, Field

from . import db
from .config import setup_logging

log = setup_logging("api")
pool: ConnectionPool | None = None


@asynccontextmanager
async def lifespan(_: FastAPI):
    global pool
    db.ensure_database()
    pool = ConnectionPool(db.conninfo(), min_size=1, max_size=5, kwargs={"row_factory": dict_row, "autocommit": True})
    try:
        yield
    finally:
        pool.close()


app = FastAPI(title="servicio-pagos", version="1.0.0", lifespan=lifespan)


@app.get("/health")
def health():
    with pool.connection() as conn:
        conn.execute("SELECT 1")
    return {"status": "UP", "service": "servicio-pagos"}


@app.get("/api/pagos/billeteras")
def listar_billeteras():
    with pool.connection() as conn:
        return conn.execute("SELECT cliente, titular, saldo_centavos AS \"saldoCentavos\", estado FROM billeteras ORDER BY cliente").fetchall()


@app.get("/api/pagos/billeteras/{cliente}")
def obtener_billetera(cliente: str):
    with pool.connection() as conn:
        b = conn.execute(
            "SELECT cliente, titular, saldo_centavos AS \"saldoCentavos\", estado FROM billeteras WHERE cliente = %s",
            (cliente,),
        ).fetchone()
    # No se registran en el log valores tomados de la solicitud HTTP (riesgo de inyeccion en logs):
    # solo datos leidos de la base. La traza con correlationId la registra servicio-pedidos.
    if b is None:
        log.info("REST GET billetera -> NO_EXISTE (404)")
        raise HTTPException(404, detail=f"el cliente {cliente} no tiene billetera registrada")
    log.info("REST GET billetera cliente=%s -> %s", b["cliente"], b["estado"])
    b["activa"] = b["estado"] == "ACTIVA"
    return b


class BilleteraIn(BaseModel):
    cliente: str = Field(min_length=1)
    titular: str = Field(min_length=1)
    saldoCentavos: int = Field(ge=0)


@app.post("/api/pagos/billeteras", status_code=201)
def crear_o_recargar_billetera(b: BilleteraIn):
    with pool.connection() as conn:
        return conn.execute(
            "INSERT INTO billeteras (cliente, titular, saldo_centavos) VALUES (%s, %s, %s) "
            "ON CONFLICT (cliente) DO UPDATE SET saldo_centavos = EXCLUDED.saldo_centavos, "
            "titular = EXCLUDED.titular, actualizado_en = now() "
            "RETURNING cliente, titular, saldo_centavos AS \"saldoCentavos\", estado",
            (b.cliente, b.titular, b.saldoCentavos),
        ).fetchone()


@app.get("/api/pagos/billeteras/{cliente}/movimientos")
def movimientos(cliente: str):
    with pool.connection() as conn:
        return conn.execute(
            "SELECT numero_pedido AS \"numeroPedido\", tipo, monto_centavos AS \"montoCentavos\", "
            "event_id AS \"eventId\", creado_en AS \"creadoEn\" FROM movimientos_billetera "
            "WHERE cliente = %s ORDER BY id", (cliente,),
        ).fetchall()


@app.get("/api/pagos/pedidos/{numero_pedido}")
def pago_de_pedido(numero_pedido: str):
    with pool.connection() as conn:
        p = conn.execute(
            "SELECT id, numero_pedido AS \"numeroPedido\", cliente, monto_centavos AS \"montoCentavos\", estado, motivo, "
            "evento_respuesta->>'eventId' AS \"eventoRespuestaId\", evento_reembolso->>'eventId' AS \"eventoReembolsoId\", "
            "creado_en AS \"creadoEn\", actualizado_en AS \"actualizadoEn\" FROM pagos WHERE numero_pedido = %s",
            (numero_pedido,),
        ).fetchone()
    if p is None:
        raise HTTPException(404, detail=f"no hay pago registrado para {numero_pedido}")
    return p


@app.get("/api/pagos/mensajes-procesados")
def mensajes_procesados(correlationId: str | None = None):
    with pool.connection() as conn:
        q = ("SELECT event_id AS \"eventId\", event_type AS \"eventType\", correlation_id AS \"correlationId\", "
             "occurred_at AS \"occurredAt\", procesado_en AS \"procesadoEn\" FROM mensajes_procesados")
        if correlationId:
            return conn.execute(q + " WHERE correlation_id = %s ORDER BY procesado_en", (correlationId,)).fetchall()
        return conn.execute(q + " ORDER BY procesado_en DESC LIMIT 50").fetchall()


class FallosIn(BaseModel):
    transitorios: int = Field(ge=0, le=10)


@app.post("/api/pagos/admin/fallos")
def configurar_fallos(f: FallosIn):
    """Inyeccion controlada de fallos transitorios en el consumidor (prueba P05)."""
    with pool.connection() as conn:
        conn.execute("UPDATE fallos_simulados SET transitorios_pendientes = %s WHERE id = 1", (f.transitorios,))
    log.warning("ADMIN: proximos %d procesamientos fallaran de forma transitoria", f.transitorios)
    return {"transitoriosPendientes": f.transitorios}


@app.get("/api/pagos/admin/fallos")
def ver_fallos():
    with pool.connection() as conn:
        r = conn.execute("SELECT transitorios_pendientes FROM fallos_simulados WHERE id = 1").fetchone()
    return {"transitoriosPendientes": r["transitorios_pendientes"]}
