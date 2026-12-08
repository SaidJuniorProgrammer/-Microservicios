"""Reglas de negocio de pagos (simulados) y procesamiento idempotente de mensajes.

Cada mensaje se procesa en UNA transaccion local que incluye:
  * el registro del eventId en mensajes_procesados (idempotencia),
  * el efecto de negocio (debito / reembolso en la billetera),
  * el evento de respuesta que se publicara (guardado junto al pago).
Si el mismo comando llega dos veces, no se repite el efecto y se devuelve la
respuesta ya guardada, con el MISMO eventId.
"""
import json
import logging
import uuid
from datetime import datetime, timezone

import psycopg
from psycopg.types.json import Jsonb

log = logging.getLogger("pagos")


class PermanentError(Exception):
    """El mensaje no cumple el contrato: nunca podra procesarse -> DLQ."""


class TransientError(Exception):
    """Fallo temporal (BD, red, fallo simulado): se reintenta un numero limitado de veces."""


def ahora_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def nuevo_evento(tipo: str, correlation_id: str, payload: dict) -> dict:
    return {
        "eventId": str(uuid.uuid4()),
        "eventType": tipo,
        "occurredAt": ahora_iso(),
        "correlationId": correlation_id,
        "source": "servicio-pagos",
        "payload": payload,
    }


ROUTING_KEYS = {
    "PagoAprobado": "pago.aprobado",
    "PagoRechazado": "pago.rechazado",
    "PagoReembolsado": "pago.reembolsado",
}


def validar_sobre(env) -> None:
    if not isinstance(env, dict):
        raise PermanentError("el mensaje no es un objeto JSON")
    for campo in ("eventId", "eventType", "correlationId", "payload"):
        if not env.get(campo):
            raise PermanentError(f"sobre invalido: falta {campo}")
    if not isinstance(env["payload"], dict):
        raise PermanentError("payload invalido")


def _consumir_fallo_simulado(conn: psycopg.Connection) -> None:
    """Fallo transitorio controlado (prueba P05). Se descuenta en su propia transaccion."""
    with conn.transaction():
        row = conn.execute(
            "UPDATE fallos_simulados SET transitorios_pendientes = transitorios_pendientes - 1 "
            "WHERE id = 1 AND transitorios_pendientes > 0 RETURNING transitorios_pendientes"
        ).fetchone()
    if row is not None:
        raise TransientError(f"fallo transitorio simulado (quedan {row[0]})")


def _registrar_mensaje(conn, env: dict) -> bool:
    cur = conn.execute(
        "INSERT INTO mensajes_procesados (event_id, event_type, correlation_id, occurred_at, payload) "
        "VALUES (%s, %s, %s, %s, %s) ON CONFLICT (event_id) DO NOTHING",
        (env["eventId"], env["eventType"], env["correlationId"], env.get("occurredAt"), Jsonb(env["payload"])),
    )
    return cur.rowcount == 1


def procesar(conn: psycopg.Connection, env: dict) -> tuple[dict, bool]:
    """Devuelve (evento_respuesta, duplicado)."""
    validar_sobre(env)
    tipo = env["eventType"]
    if tipo == "PagoSolicitado":
        handler = _procesar_pago
    elif tipo == "ReembolsoSolicitado":
        handler = _procesar_reembolso
    else:
        raise PermanentError(f"tipo de mensaje no soportado: {tipo}")

    _consumir_fallo_simulado(conn)
    try:
        with conn.transaction():
            nuevo = _registrar_mensaje(conn, env)
            respuesta, duplicado = handler(conn, env)
            return respuesta, (duplicado or not nuevo)
    except psycopg.OperationalError as e:
        raise TransientError(f"base de datos no disponible: {e}") from e


def _procesar_pago(conn, env: dict) -> tuple[dict, bool]:
    p = env["payload"]
    numero, cliente, monto = p.get("numeroPedido"), p.get("cliente"), p.get("montoCentavos")
    if not numero or not cliente or not isinstance(monto, int) or monto <= 0:
        raise PermanentError("payload de PagoSolicitado invalido: numeroPedido, cliente y montoCentavos>0 son obligatorios")

    previo = conn.execute(
        "SELECT evento_respuesta FROM pagos WHERE numero_pedido = %s", (numero,)
    ).fetchone()
    if previo:
        return previo[0], True

    billetera = conn.execute(
        "SELECT saldo_centavos, estado FROM billeteras WHERE cliente = %s FOR UPDATE", (cliente,)
    ).fetchone()

    pago_id = "PAG-" + uuid.uuid4().hex[:8].upper()
    corr = env["correlationId"]
    if billetera is None:
        estado, motivo = "RECHAZADO", f"el cliente {cliente} no tiene billetera"
    elif billetera[1] != "ACTIVA":
        estado, motivo = "RECHAZADO", f"billetera {billetera[1]}"
    elif billetera[0] < monto:
        estado, motivo = "RECHAZADO", f"saldo insuficiente (disponible {billetera[0]}, requerido {monto} centavos)"
    else:
        estado, motivo = "APROBADO", None

    if estado == "APROBADO":
        saldo = conn.execute(
            "UPDATE billeteras SET saldo_centavos = saldo_centavos - %s, actualizado_en = now() "
            "WHERE cliente = %s RETURNING saldo_centavos", (monto, cliente),
        ).fetchone()[0]
        conn.execute(
            "INSERT INTO movimientos_billetera (cliente, numero_pedido, tipo, monto_centavos, event_id) "
            "VALUES (%s, %s, 'DEBITO', %s, %s)", (cliente, numero, monto, env["eventId"]),
        )
        respuesta = nuevo_evento("PagoAprobado", corr, {
            "numeroPedido": numero, "pagoId": pago_id, "montoCentavos": monto, "saldoRestanteCentavos": saldo,
        })
    else:
        respuesta = nuevo_evento("PagoRechazado", corr, {"numeroPedido": numero, "pagoId": pago_id, "motivo": motivo})

    conn.execute(
        "INSERT INTO pagos (id, numero_pedido, cliente, monto_centavos, estado, motivo, evento_respuesta) "
        "VALUES (%s, %s, %s, %s, %s, %s, %s)",
        (pago_id, numero, cliente, monto, estado, motivo, Jsonb(respuesta)),
    )
    log.info("correlationId=%s eventId=%s PAGO %s pedido=%s cliente=%s monto=%s motivo=%s",
             corr, env["eventId"], estado, numero, cliente, monto, motivo)
    return respuesta, False


def _procesar_reembolso(conn, env: dict) -> tuple[dict, bool]:
    p = env["payload"]
    numero = p.get("numeroPedido")
    if not numero:
        raise PermanentError("payload de ReembolsoSolicitado invalido: falta numeroPedido")

    pago = conn.execute(
        "SELECT id, cliente, monto_centavos, estado, evento_reembolso FROM pagos WHERE numero_pedido = %s FOR UPDATE",
        (numero,),
    ).fetchone()
    if pago is None:
        raise PermanentError(f"no existe un pago para el pedido {numero}")
    pago_id, cliente, monto, estado, evento_reembolso = pago
    if evento_reembolso is not None:
        return evento_reembolso, True

    corr = env["correlationId"]
    reembolsado = 0
    if estado == "APROBADO":
        conn.execute(
            "UPDATE billeteras SET saldo_centavos = saldo_centavos + %s, actualizado_en = now() WHERE cliente = %s",
            (monto, cliente),
        )
        conn.execute(
            "INSERT INTO movimientos_billetera (cliente, numero_pedido, tipo, monto_centavos, event_id) "
            "VALUES (%s, %s, 'REEMBOLSO', %s, %s)", (cliente, numero, monto, env["eventId"]),
        )
        reembolsado = monto
    respuesta = nuevo_evento("PagoReembolsado", corr, {
        "numeroPedido": numero, "pagoId": pago_id, "montoCentavos": reembolsado,
        "motivo": p.get("motivo"),
    })
    conn.execute(
        "UPDATE pagos SET estado = CASE WHEN estado = 'APROBADO' THEN 'REEMBOLSADO' ELSE estado END, "
        "evento_reembolso = %s, actualizado_en = now() WHERE numero_pedido = %s",
        (Jsonb(respuesta), numero),
    )
    log.info("correlationId=%s eventId=%s REEMBOLSO pedido=%s cliente=%s monto=%s (compensacion)",
             corr, env["eventId"], numero, cliente, reembolsado)
    return respuesta, False


def dumps(obj) -> bytes:
    return json.dumps(obj, ensure_ascii=False).encode("utf-8")
