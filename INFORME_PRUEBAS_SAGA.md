# Informe de pruebas experimentales P01–P10
## Más allá de REST: sistema distribuido orientado a eventos

**Universidad Estatal Península de Santa Elena (UPSE)** · Aplicaciones Distribuidas
**Equipo:** Said Pinto · Oscar Gonabay · Jaen Estalin

### Metodología

Los 10 escenarios se ejecutaron sobre el sistema en funcionamiento (`docker compose up --build -d`, 12 contenedores)
con `.\scripts\saga\run_all_saga.ps1`. Cada script provoca el escenario, mide el resultado con consultas reales
(API del Gateway, base de datos de cada servicio, API de management de RabbitMQ, logs de los contenedores) y marca
cada verificación como `[OK]` o `[FALLO]`. La salida completa y sin editar de la ejecución está en
[evidencias/ejecucion_p01_p10_saga.txt](evidencias/ejecucion_p01_p10_saga.txt): **38 verificaciones OK, 0 fallidas**.

Antes de cada escenario se restablece el saldo de las billeteras de prueba para que la suite sea repetible.
Los números de pedido (`PED-…`), `eventId` e IPs cambian en cada ejecución.

### Resumen

| Prueba | Escenario | Resultado esperado | Resultado obtenido | Evidencia | Conclusión |
|---|---|---|---|---|---|
| P01 | Flujo distribuido exitoso | 202 y estado final `COMPLETADO`; llamada REST Java→Python y gRPC Java→Go; eventos publicados; efectos en las 3 bases | `PED-30F891CD`: `PAGO_PENDIENTE → ENVIO_PENDIENTE → COMPLETADO` en ≈1 s; stock 44→43; pago `PAG-F1CFAFCA` APROBADO (85 300 centavos); guía `GUIA-006B8C38` en `logistica_db`; outbox con 2 eventos ENVIADO | `p01_flujo_exitoso.ps1`; evidencia líneas 1–90 | El proceso combina 3 comunicaciones síncronas y 4 mensajes asíncronos, con un `correlationId` común visible en los logs de Java, Python y Go. |
| P02 | Consumidor fuera de servicio | Los mensajes esperan en la cola; los pedidos quedan en un estado intermedio | Con `servicio-pagos-worker` detenido: `pagos.solicitudes` con **2 mensajes listos y 0 consumidores**; `PED-72F3F387` y `PED-8BEF7997` en `PAGO_PENDIENTE`. La API REST de pagos siguió respondiendo | `p02_consumidor_caido.ps1` | La cola durable desacopla temporalmente al productor del consumidor: el checkout no se bloquea. |
| P03 | Recuperación y consistencia eventual | Al reiniciar, se procesan los pendientes y los estados convergen | Al reiniciar el worker, ambos pedidos llegan a `COMPLETADO`; la cola queda en 0 con 1 consumidor | `p03_recuperacion_consumidor.ps1` | Consistencia eventual: el sistema converge sin intervención manual. |
| P04 | Entrega duplicada | El mismo `eventId` no repite efectos | `PED-7F0B047F`: el outbox reenvió `PagoSolicitado` con el mismo `eventId` y se reinyectó `EnvioSolicitado` en RabbitMQ. Saldo 496 150 → 496 150; 1 movimiento de billetera; 1 envío; la Saga sigue con 3 pasos. Python, Go y Java registran `DUPLICADO` | `p04_entrega_duplicada.ps1` | Idempotencia por `eventId` en los tres consumidores; las respuestas duplicadas conservan su `eventId` y también se descartan. |
| P05 | Error transitorio durante el consumo | Reintentos limitados y recuperación | Con 2 fallos simulados, `PED-5ECCB0D5` hizo los reintentos 1/3 y 2/3 por `pagos.solicitudes.retry` (3 s cada uno), se procesó en el intento 3 y quedó `COMPLETADO` en 7,9 s. No llegó a la DLQ | `p05_error_transitorio.ps1` | El reintento diferido no bloquea la cola ni reencola en bucle. |
| P06 | Mensaje no procesable | El mensaje va a la DLQ y no bloquea el flujo | Un `PagoSolicitado` con `montoCentavos=-500` y un mensaje no-JSON pasaron a `pagos.solicitudes.dlq` (6→8) con `x-error-reason`; el pedido siguiente `PED-9BE6FEB7` se completó | `p06_mensaje_no_procesable.ps1` | Los errores permanentes se aíslan sin reintentos inútiles. |
| P07 | Saga y compensación | Compensación persistida y estado final coherente | **A)** `PED-003A9E75`: pago rechazado (saldo insuficiente) → reserva `LIBERADA`, stock 75→73→75, `CANCELADO_COMPENSADO`. **B)** `PED-F4399490`: pago aprobado y envío fallido (cupo agotado en Loja) → stock liberado + `ReembolsoSolicitado` → pago `REEMBOLSADO`, movimientos DEBITO y REEMBOLSO, saldo 300 000→300 000, `CANCELADO_COMPENSADO` | `p07_saga_compensacion.ps1` | Las compensaciones cambian el estado de negocio en `productos_db` y `pagos_db`; el historial muestra cada transición. |
| P08 | Caída del broker / Outbox | Cambio local + outbox PENDIENTE; al volver el broker, despacho sin duplicados | Con RabbitMQ detenido: `PED-B8B251B4` aceptado (202) en `PAGO_PENDIENTE`; `PagoSolicitado` PENDIENTE con `ultimoError=Connect timed out`. Al reiniciar el broker se publicó (intento 12) y la Saga llegó a `COMPLETADO` con un solo DÉBITO | `p08_caida_broker_outbox.ps1` | El outbox hace atómicos el cambio local y el evento; los consumidores Python y Go se reconectan solos. |
| P09 | Java → Go mediante gRPC | Contrato `.proto`, respuesta de Go usada por Java | `grpcurl` lista `logistica.v1.LogisticaService` y su descripción (reflection); llamada directa OK. Checkout a Quito: costo de envío 9,00 de Go incluido en el total (2 × 35,50 + 9 = 80,00) y cotización persistida en `logistica_db`. Galápagos → 422 sin reservar stock | `p09_grpc_java_go.ps1` | gRPC aporta un dato necesario para el negocio (costo y cobertura), con una finalidad distinta de los eventos. |
| P10 | Fallo del servicio Go | Deadline/error tratado, estado coherente y recuperación | Go pausado: **503 en 2,02 s** (`DEADLINE_EXCEEDED`). Go detenido: **503 en 2,02 s** (`DEADLINE_EXCEEDED`). Pedidos en la BD 50→50 y stock sin cambios. Tras reiniciar Go, el primer checkout (`PED-86E031EA`) respondió 202 y llegó a `COMPLETADO` | `p10_fallo_go.ps1` | No hay éxito falso ni reservas huérfanas: la cotización se pide antes de reservar stock. |

### Observaciones y limitaciones encontradas

* **P10 – `UNAVAILABLE` vs. `DEADLINE_EXCEEDED`:** con el contenedor Go detenido se esperaba `UNAVAILABLE`, pero se observó
  `DEADLINE_EXCEEDED`: el canal gRPC de Java queda esperando una conexión (`waiting_for_connection`) hasta agotar el
  deadline. El deadline es lo que acota el tiempo de respuesta al cliente. Tras un fallo, el cliente llama a
  `resetConnectBackoff()` para reconectar de inmediato cuando Go vuelve.
* **Fallo encontrado y corregido durante las pruebas (P08):** en la primera ejecución, el worker Python terminaba al detenerse RabbitMQ
  porque el nombre `rabbitmq` deja de resolverse (`socket.gaierror`) y esa excepción no se capturaba. Se corrigió el bucle de
  reconexión (captura `OSError`) y se añadió `restart: unless-stopped` a los servicios nuevos.
* **Estadísticas de RabbitMQ Management:** los contadores de mensajes se refrescan cada ~5 s, por eso los scripts esperan a que la
  condición se cumpla en lugar de leer una sola vez.
* **DLQ:** un mensaje que agota los reintentos queda en la DLQ y el pedido permanece en su estado intermedio; el
  reprocesamiento es manual (desde RabbitMQ Management). No hay un timeout automático de la Saga.
* **Garantía de entrega:** al menos una vez. Los duplicados existen (P04, P08) y se neutralizan con idempotencia; no se afirma un
  procesamiento exactamente una vez en el transporte.
