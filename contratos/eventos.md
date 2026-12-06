# Contratos de eventos y comandos (RabbitMQ)

Todos los mensajes de negocio viajan como JSON (`content_type: application/json`,
`delivery_mode: 2` = persistente) con el mismo **sobre** (envelope):

```json
{
  "eventId": "8b0d6c1e-3f0a-4d43-9b55-2a5f0d1e7c11",
  "eventType": "PagoSolicitado",
  "occurredAt": "2026-12-06T18:20:11.512Z",
  "correlationId": "PED-1A2B3C4D",
  "source": "servicio-pedidos",
  "payload": { }
}
```

| Campo | Descripcion |
|---|---|
| `eventId` | UUID unico del mensaje. Clave de idempotencia de **todos** los consumidores (tabla `mensajes_procesados`). |
| `eventType` | Tipo de evento/comando. |
| `occurredAt` | Fecha ISO-8601 UTC en la que se genero. |
| `correlationId` | Identificador del proceso de negocio (= numero de pedido / id de la Saga). Aparece en todos los logs. |
| `source` | Servicio que lo publico. |
| `payload` | Datos minimos del contrato (abajo). |

Las propiedades AMQP `message_id` y `correlation_id` replican `eventId` y `correlationId`.

## Exchange y colas

* Exchange: **`ecommerce.events`** (tipo `topic`, durable).
* Cada cola de negocio `Q` tiene dos colas auxiliares, publicadas mediante el exchange por defecto (`""`):
  * `Q.retry`: durable, `x-message-ttl=3000`, `x-dead-letter-exchange=""`, `x-dead-letter-routing-key=Q` -> reintento diferido (vuelve a `Q` a los 3 s).
  * `Q.dlq`: cola de mensajes fallidos. `Q` declara `x-dead-letter-routing-key=Q.dlq`, de modo que un `nack(requeue=false)` tambien termina en la DLQ.
* Reintentos: cabecera `x-retry-count`; **maximo 3 reintentos**. Al agotarse, o ante un error permanente (mensaje invalido), el mensaje se publica en `Q.dlq` y se confirma (ACK) el original: no hay bucles infinitos de reencolado.

| Cola (consumidor) | Routing keys (bindings) | Declarada por |
|---|---|---|
| `pagos.solicitudes` (Python - servicio-pagos-worker) | `pago.solicitado`, `pago.reembolso.solicitado` | servicio-pagos |
| `logistica.envios` (Go - servicio-logistica) | `envio.solicitado` | servicio-logistica |
| `pedidos.saga` (Java - servicio-pedidos, orquestador) | `pago.aprobado`, `pago.rechazado`, `pago.reembolsado`, `envio.programado`, `envio.fallido` | servicio-pedidos |

## Mensajes

| eventType | Routing key | Productor | Consumidor | Payload |
|---|---|---|---|---|
| `PagoSolicitado` (comando) | `pago.solicitado` | Java (outbox) | Python | `numeroPedido`, `cliente`, `montoCentavos` |
| `PagoAprobado` | `pago.aprobado` | Python | Java | `numeroPedido`, `pagoId`, `montoCentavos`, `saldoRestanteCentavos` |
| `PagoRechazado` | `pago.rechazado` | Python | Java | `numeroPedido`, `motivo` |
| `EnvioSolicitado` (comando) | `envio.solicitado` | Java (outbox) | Go | `numeroPedido`, `ciudadDestino`, `cantidad`, `cotizacionId` |
| `EnvioProgramado` | `envio.programado` | Go | Java | `numeroPedido`, `numeroGuia`, `zona`, `fechaEstimada` |
| `EnvioFallido` | `envio.fallido` | Go | Java | `numeroPedido`, `motivo` |
| `ReembolsoSolicitado` (comando de compensacion) | `pago.reembolso.solicitado` | Java (outbox) | Python | `numeroPedido`, `motivo` |
| `PagoReembolsado` | `pago.reembolsado` | Python | Java | `numeroPedido`, `pagoId`, `montoCentavos` |

Montos siempre en **centavos** (entero) para evitar errores de redondeo.

Los eventos de respuesta (`PagoAprobado`, `EnvioProgramado`, etc.) guardan su `eventId` junto al
efecto de negocio. Si el comando llega duplicado, el consumidor **no repite el efecto** y vuelve a
publicar la misma respuesta con el **mismo** `eventId`, de modo que el orquestador tambien la descarta
si ya la habia procesado.
