# Más allá de REST: sistema distribuido orientado a eventos

**Universidad Estatal Península de Santa Elena (UPSE)** · Aplicaciones Distribuidas · Reto técnico integrador
**Equipo:** Said Pinto · Oscar Gonabay · Jaen Estalin

Evolución del proyecto anterior (Eureka + Gateway + pedidos/productos + PostgreSQL replicado) hacia un
sistema **orientado a eventos y políglota**: Java (Spring Boot), **Python (FastAPI)** y **Go**, comunicados
por **REST**, **gRPC** y **RabbitMQ**, con una **Saga orquestada**, **compensaciones reales**,
**Transactional Outbox** y **consumidores idempotentes**.

> El taller anterior (descubrimiento, balanceo y réplicas PostgreSQL) se conserva operativo y documentado
> en el [Anexo A](#anexo-a--taller-anterior-eureka-balanceo-y-persistencia-replicada).

---

## 1. Problema de negocio: checkout de un pedido (comercio electrónico)

Se mantiene el dominio anterior. El proceso distribuido es:

**Pedido → reservar inventario → cobrar → programar envío**

| Capacidad | Servicio | Tecnología | Reglas principales | Datos de los que es autoridad |
|---|---|---|---|---|
| **Pedidos** (coordinación) | `servicio-pedidos` (A) | Java / Spring Boot | Orquesta la Saga; solo avanza si el estado actual es el esperado; calcula el total (productos + envío). | `pedidos_db`: `pedidos`, `saga_historial`, `outbox_eventos`, `mensajes_procesados` |
| **Inventario** | `servicio-productos` | Java / Spring Boot | Reserva stock solo si hay disponible; una reserva por pedido; liberar devuelve el stock una sola vez. | `productos_db`: `productos`, `reservas_stock` |
| **Pagos** (simulados) | `servicio-pagos` (B) | Python / FastAPI | Cobra de una billetera ACTIVA con saldo suficiente; rechaza en otro caso; reembolsa un pago aprobado una sola vez. | `pagos_db`: `billeteras`, `pagos`, `movimientos_billetera`, `mensajes_procesados` |
| **Logística** | `servicio-logistica` (C) | Go | Cotiza envío según cobertura por ciudad; programa el despacho solo si queda cupo diario. | `logistica_db`: `zonas_cobertura`, `cotizaciones`, `envios`, `mensajes_procesados` |

Las cuatro bases viven en la misma instancia PostgreSQL (`postgres-primary`), pero **cada servicio solo
se conecta a la suya**: ningún servicio lee ni escribe tablas de otro; todo intercambio es por REST, gRPC o mensajes.

### Saga (orquestación) y estados persistidos

```mermaid
stateDiagram-v2
    [*] --> PAGO_PENDIENTE: POST /checkout\n(billetera OK por REST, cotización OK por gRPC,\nstock reservado por Feign)
    PAGO_PENDIENTE --> ENVIO_PENDIENTE: PagoAprobado
    PAGO_PENDIENTE --> CANCELADO_COMPENSADO: PagoRechazado\n[compensación: liberar stock]
    ENVIO_PENDIENTE --> COMPLETADO: EnvioProgramado
    ENVIO_PENDIENTE --> COMPENSANDO: EnvioFallido\n[compensación: liberar stock\n+ ReembolsoSolicitado]
    COMPENSANDO --> CANCELADO_COMPENSADO: PagoReembolsado
```

* **Estados intermedios:** `PAGO_PENDIENTE`, `ENVIO_PENDIENTE`, `COMPENSANDO`. **Éxito:** `COMPLETADO`. **Fallo compensado:** `CANCELADO_COMPENSADO`.
* Cada transición se guarda en `saga_historial` (estado anterior/nuevo, evento que la causó, `eventId`) y es consultable en `GET /api/pedidos/{numeroPedido}/saga`.
* **Compensaciones reales y persistentes:**
  * *Liberar inventario:* `reservas_stock.estado = LIBERADA` y el stock vuelve a `productos.stock`.
  * *Reembolsar el pago:* `pagos.estado = REEMBOLSADO`, movimiento `REEMBOLSO` en `movimientos_billetera` y el saldo vuelve a la billetera.

**¿Por qué orquestación y no coreografía?** El proceso tiene dos ramas de compensación distintas (pago
rechazado vs. envío fallido) y el reembolso solo tiene sentido si el pago se aprobó antes. Con un
coordinador explícito (`servicio-pedidos`) la lógica de transiciones y compensaciones está en un solo
lugar, el estado completo del proceso es consultable en una tabla y los servicios de pagos y logística no
necesitan conocer el resto del flujo (solo reciben comandos y responden eventos). El costo es un punto
central de coordinación, mitigado porque el orquestador está replicado (2 instancias) y su estado está en la base de datos.

---

## 2. Arquitectura

```mermaid
flowchart TD
    C["Cliente HTTP / Postman / scripts"] -->|HTTP :8080| GW["Spring Cloud Gateway"]
    GW -.->|registro| EUR["Eureka :8761"]
    GW -->|"lb://servicio-pedidos (Eureka)"| PED["Servicio A · servicio-pedidos x2\nJava / Spring Boot\nOrquestador de la Saga + Outbox"]
    GW -->|"lb://servicio-productos (Eureka)"| PROD["servicio-productos\nJava / Spring Boot\nInventario y reservas"]
    GW -->|"http://servicio-pagos:8000 (DNS Compose)"| PAG["Servicio B · servicio-pagos\nPython / FastAPI"]

    PED -->|"REST síncrono: GET /api/pagos/billeteras/{cliente}"| PAG
    PED -->|"gRPC unary síncrono: CotizarEnvio (deadline 2 s)"| LOG["Servicio C · servicio-logistica\nGo · gRPC :50051"]
    PED -->|"Feign síncrono: reservar / liberar stock"| PROD

    subgraph MQ["RabbitMQ · exchange topic ecommerce.events"]
        Q1["pagos.solicitudes\n(+ .retry, .dlq)"]
        Q2["logistica.envios\n(+ .retry, .dlq)"]
        Q3["pedidos.saga\n(+ .retry, .dlq)"]
    end

    PED -->|"outbox: PagoSolicitado, ReembolsoSolicitado"| Q1
    PED -->|"outbox: EnvioSolicitado"| Q2
    Q1 --> WRK["servicio-pagos-worker\nPython (consumidor)"]
    WRK -->|"PagoAprobado / PagoRechazado / PagoReembolsado"| Q3
    Q2 --> LOG
    LOG -->|"EnvioProgramado / EnvioFallido"| Q3
    Q3 --> PED

    PED --> DB1[("pedidos_db")]
    PROD --> DB2[("productos_db")]
    PAG --> DB3[("pagos_db")]
    WRK --> DB3
    LOG --> DB4[("logistica_db")]
```

* **Java** se descubre por **Eureka** y el Gateway lo balancea (`lb://`). **Python y Go** se localizan por el **nombre de servicio de Docker Compose** (`servicio-pagos`, `servicio-logistica`); no se registran en Eureka ni se usan IPs fijas.
* `servicio-pagos` y `servicio-pagos-worker` son **el mismo servicio B** (mismo código, imagen y base de datos) ejecutado en dos procesos: la API REST y el consumidor. Así se puede detener el consumidor (P02/P03) sin que deje de responder la validación REST.
* La topología PostgreSQL con réplicas y el balanceo del taller anterior siguen operativos para `servicio-pedidos`.

### Matriz de componentes

| Contenedor | Tecnología | Puerto host | Función |
|---|---|---|---|
| `api-gateway` | Spring Cloud Gateway | 8080 | Punto de entrada HTTP |
| `eureka-server` | Spring Cloud Eureka | 8761 | Descubrimiento de servicios Java |
| `servicio-pedidos-1/2` | Java 21 / Spring Boot 3.2 | – | Servicio A: pedidos, orquestador, outbox, cliente gRPC |
| `servicio-productos` | Java 21 / Spring Boot 3.2 | – | Inventario y reservas |
| `servicio-pagos` | Python 3.12 / FastAPI | 8000 | Servicio B: API REST de pagos |
| `servicio-pagos-worker` | Python 3.12 / pika | – | Servicio B: consumidor de `pagos.solicitudes` |
| `servicio-logistica` | Go 1.23 / grpc-go | 50051 | Servicio C: servidor gRPC + consumidor de `logistica.envios` |
| `rabbitmq` | RabbitMQ 3.13 + management | 5672, 15672 | Broker de mensajería |
| `postgres-primary` / `-replica-1` / `-replica-2` | PostgreSQL 16 | 5440 / 5441 / 5442 | Persistencia (primario + réplicas) |

---

## 3. Contratos

### 3.1 Comunicación síncrona vs. asíncrona

| Comunicación | Tipo | Protocolo | Por qué |
|---|---|---|---|
| Cliente → Gateway → pedidos (`POST /api/pedidos/checkout`) | Síncrona | REST | El cliente necesita saber de inmediato si el pedido fue **aceptado** (202) o rechazado (4xx/503). |
| pedidos → pagos: validar billetera | Síncrona | **REST** (Java → Python) | Validación previa barata; si el cliente no tiene billetera activa no tiene sentido reservar stock ni iniciar la Saga. Finalidad distinta del cobro. |
| pedidos → logística: cotizar envío | Síncrona | **gRPC** (Java → Go) | El costo de envío forma parte del total y la cobertura decide si se acepta el pedido: se necesita la respuesta ya. Contrato tipado (`.proto`), deadline explícito. |
| pedidos → productos: reservar / liberar stock | Síncrona | REST (Feign + Eureka) | Reutiliza la integración anterior; la reserva debe confirmarse antes de aceptar el pedido. |
| Cobro, despacho, reembolso | **Asíncrona** | **RabbitMQ** | Pasos que pueden tardar o fallar temporalmente; no deben bloquear al cliente y deben sobrevivir a la caída de un consumidor o del broker (colas durables + outbox). |

### 3.2 REST (Servicio B · Python)

| Método y ruta (vía Gateway `:8080` o directo `:8000`) | Uso |
|---|---|
| `GET /api/pagos/billeteras/{cliente}` | **Usada por Java en el checkout.** 200 `{cliente, titular, saldoCentavos, estado, activa}` · 404 sin billetera |
| `GET /api/pagos/billeteras` · `POST /api/pagos/billeteras` | Listar / crear o recargar billetera `{cliente, titular, saldoCentavos}` |
| `GET /api/pagos/billeteras/{cliente}/movimientos` | Débitos y reembolsos (evidencia de no duplicación) |
| `GET /api/pagos/pedidos/{numeroPedido}` | Pago registrado para un pedido |
| `GET /api/pagos/mensajes-procesados?correlationId=` | Registro de idempotencia del consumidor |
| `POST /api/pagos/admin/fallos` `{transitorios:n}` | Inyección controlada de fallos transitorios (P05) |

Billeteras de ejemplo: `cliente-001` (5 000.00), `cliente-002` (3 000.00), `cliente-sin-saldo` (20.00), `cliente-bloqueado` (BLOQUEADA).

### 3.3 REST (Servicio A · Java)

| Método y ruta | Uso |
|---|---|
| `POST /api/pedidos/checkout` `{cliente, productoCodigo, cantidad, ciudadDestino}` | Inicia la Saga. **202** `{numeroPedido, estado, precioTotal, costoEnvio, cotizacionId}` · 400/404/409/422 regla de negocio · **503** dependencia síncrona caída (no se crea nada) |
| `GET /api/pedidos/{numeroPedido}/saga` | Estado de la Saga: pedido, historial, outbox y mensajes procesados |
| `GET /api/pedidos/outbox?estado=PENDIENTE` | Eventos del outbox |
| `POST /api/pedidos/outbox/{eventId}/reenviar` | Vuelve a dejar un evento PENDIENTE (simula “publicado pero no marcado”, P04) |
| `POST /api/productos/{codigo}/reservas?cantidad=&numeroPedido=` · `POST /api/productos/reservas/{numeroPedido}/liberar` · `GET /api/productos/reservas/{numeroPedido}` | Reserva / compensación de inventario |

### 3.4 gRPC (Servicio C · Go)

Contrato: [`proto/logistica.proto`](proto/logistica.proto) — `logistica.v1.LogisticaService/CotizarEnvio` (unary).
El servidor Go y el cliente Java se **generan del mismo archivo** (Go: [`servicio-logistica/generate.sh`](servicio-logistica/generate.sh), código en `servicio-logistica/gen/`; Java: `protobuf-maven-plugin` durante el build).

```proto
rpc CotizarEnvio (CotizarEnvioRequest) returns (CotizarEnvioResponse);
message CotizarEnvioRequest  { string correlation_id = 1; string ciudad_destino = 2; int32 cantidad = 3; }
message CotizarEnvioResponse { bool cobertura = 1; string cotizacion_id = 2; string zona = 3;
                               int64 costo_centavos = 4; int32 dias_estimados = 5; string mensaje = 6; }
```

* **Deadline** de 2 s en cada llamada (`LOGISTICA_GRPC_DEADLINE_MS`). `DEADLINE_EXCEEDED`/`UNAVAILABLE` → **HTTP 503** y no se crea el pedido ni se reserva stock (no hay éxito falso). `INVALID_ARGUMENT` → 400.
* Cobertura: Santa Elena, La Libertad, Salinas, Guayaquil, Manta, Quito, Cuenca, **Loja** (cobertura pero cupo de despacho 0, usada para forzar `EnvioFallido`). Galápagos: sin cobertura (422).

### 3.5 Eventos y RabbitMQ

Detalle completo en [`contratos/eventos.md`](contratos/eventos.md). Resumen:

* Exchange **`ecommerce.events`** (topic, durable). Sobre común: `eventId`, `eventType`, `occurredAt`, `correlationId` (= número de pedido), `source`, `payload`.
* Colas durables y mensajes persistentes (`delivery_mode=2`); publicaciones con **publisher confirms** y `mandatory=true` (un mensaje no enrutable o sin confirmación se trata como fallo, no como éxito).

| Cola (consumidor) | Bindings (routing keys) | Mensajes |
|---|---|---|
| `pagos.solicitudes` (Python) | `pago.solicitado`, `pago.reembolso.solicitado` | `PagoSolicitado`, `ReembolsoSolicitado` |
| `logistica.envios` (Go) | `envio.solicitado` | `EnvioSolicitado` |
| `pedidos.saga` (Java) | `pago.aprobado`, `pago.rechazado`, `pago.reembolsado`, `envio.programado`, `envio.fallido` | respuestas de pagos y logística |

Participación: **Java** produce (outbox) y consume; **Python** consume y produce; **Go** consume y produce.

---

## 4. Robustez: ACK, reintentos, DLQ, idempotencia y outbox

* **ACK después del efecto:** los tres consumidores usan ACK manual y lo envían solo después del `COMMIT` en PostgreSQL y de que el broker confirmó la publicación de la respuesta.
* **Reintentos limitados:** ante un error transitorio el mensaje se republica en `Q.retry` (TTL 3 s, *dead-letter* de vuelta a `Q`) con la cabecera `x-retry-count`; **máximo 3 reintentos**. No se usa `requeue=true` en bucle.
* **DLQ:** ante un error permanente (JSON inválido, contrato incumplido, pedido inexistente) o al agotar los reintentos, el mensaje va a `Q.dlq` con la cabecera `x-error-reason`. Si incluso esa publicación fallara, `nack(requeue=false)` lo envía a la DLQ por `x-dead-letter-routing-key`.
* **Idempotencia (conocimiento previo aplicado):** cada consumidor registra el `eventId` en `mensajes_procesados` **en la misma transacción** que el efecto. Además, las respuestas (`PagoAprobado`, `EnvioProgramado`, …) se guardan junto al efecto: si un comando llega duplicado, no se repite el efecto y se reenvía la **misma** respuesta con el **mismo** `eventId`, que el orquestador también descarta. Las reservas y liberaciones de stock son idempotentes por `numeroPedido`.
* **Transactional Outbox (Java):** el cambio de estado del pedido y el evento (`PagoSolicitado`, `EnvioSolicitado`, `ReembolsoSolicitado`) se guardan en la misma transacción (`outbox_eventos`). `OutboxDispatcher` (cada 1 s) toma los PENDIENTES con `FOR UPDATE SKIP LOCKED` (las 2 instancias no publican el mismo), publica, espera la confirmación y solo entonces marca `ENVIADO`. Si el broker no está, el evento queda PENDIENTE (con `intentos` y `ultimoError`) y se despacha cuando vuelve.
  * **¿Qué pasa si se publica pero el proceso cae antes de marcarlo?** La transacción que lo marcaría `ENVIADO` no se confirma: el evento sigue `PENDIENTE` y se **vuelve a publicar con el mismo `eventId`** (entrega al menos una vez). El consumidor lo detecta en `mensajes_procesados` y no repite el cobro ni el despacho. Esto se demuestra en P04 con `POST /api/pedidos/outbox/{eventId}/reenviar`.
* **Trazabilidad:** todos los logs llevan `correlationId=<numeroPedido>` y `eventId=<uuid>` (Java, Python y Go).

### Límites y garantías

* **Garantía:** entrega *al menos una vez* + consumidores idempotentes ⇒ cada efecto de negocio se aplica **una sola vez**. No se afirma “exactamente una vez” en el transporte.
* **Consistencia eventual:** entre el 202 del checkout y el estado final hay estados intermedios visibles (`PAGO_PENDIENTE`, `ENVIO_PENDIENTE`).
* Un mensaje que agota sus reintentos queda en la DLQ y el pedido permanece en su estado intermedio: **el reprocesamiento de la DLQ es manual** (desde RabbitMQ Management, moviendo el mensaje a la cola original). No hay un timeout de Saga que cancele automáticamente pedidos atascados.
* La compensación “liberar stock” es una llamada síncrona (Feign) dentro del consumidor: si `servicio-productos` no responde, la transacción local se revierte y el evento se reintenta (máx. 3) antes de ir a la DLQ.
* Solo Java usa outbox. Python y Go publican su respuesta después del commit; si caen entre el commit y la publicación, el mensaje original no fue confirmado (sin ACK) y se reentrega, y la idempotencia reenvía la respuesta guardada.
* Los pagos son **simulados** (billeteras en `pagos_db`).
* **Transporte:** dentro de la red privada de Docker Compose, AMQP va sin cifrar. El servicio Go admite `RABBITMQ_TLS=true` (AMQPS, puerto 5671) para un broker con TLS; en Java y Python equivale a habilitar SSL en el cliente. Las imágenes del servicio Python instalan solo wheels con hashes verificados (`servicio-pagos/requirements.txt`) y se ejecutan sin privilegios de root.

### REST vs. gRPC vs. mensajería: diferencias observadas

| | REST (Java→Python) | gRPC (Java→Go) | RabbitMQ |
|---|---|---|---|
| Acoplamiento temporal | Ambos deben estar activos | Ambos deben estar activos | El consumidor puede estar caído: los mensajes esperan en la cola (P02/P03) |
| Contrato | JSON implícito, documentado | `.proto` tipado; cliente y servidor generados | Sobre JSON documentado (`contratos/eventos.md`) |
| Fallo del receptor | Excepción / timeout → 503 | `DEADLINE_EXCEEDED` / `UNAVAILABLE` con deadline explícito → 503 | El productor no se entera; reintento, DLQ y outbox gestionan el fallo |
| Respuesta | Inmediata | Inmediata (unary) | Diferida (otro evento) |
| Uso elegido | Validación previa | Cálculo que forma parte del pedido | Pasos largos o que pueden fallar temporalmente |

En P10 se observó que, con Go detenido, el cliente gRPC no falla de inmediato: espera una conexión hasta agotar el deadline (2 s). Sin deadline, la solicitud HTTP del cliente quedaría bloqueada.

---

## 5. Ejecución

### Requisitos
Docker Desktop (Compose v2) y PowerShell 7 (para los scripts). No se necesita Java, Maven, Go, Python ni `protoc` local: todo se compila en las imágenes.

### Pasos
```powershell
git clone https://github.com/SaidJuniorProgrammer/-Microservicios.git
cd -Microservicios
Copy-Item .env.example .env          # valores de ejemplo, sin secretos reales
docker compose up --build -d
docker compose ps                    # 12 contenedores en running/healthy
```

### Verificación rápida
```powershell
# Checkout completo (REST Java->Python, gRPC Java->Go, RabbitMQ, Saga)
$b = @{cliente="cliente-001"; productoCodigo="PROD-002"; cantidad=1; ciudadDestino="Guayaquil"} | ConvertTo-Json
$r = Invoke-RestMethod http://localhost:8080/api/pedidos/checkout -Method Post -Body $b -ContentType application/json
Start-Sleep 3
(Invoke-RestMethod "http://localhost:8080/api/pedidos/$($r.numeroPedido)/saga").historial
```
* RabbitMQ Management: <http://localhost:15672> (usuario/contraseña de `.env`, por defecto `ecommerce` / `ecommerce_pass`).
* Eureka: <http://localhost:8761>.
* gRPC con grpcurl (reflection habilitada, sin instalar nada):
  ```powershell
  docker run --rm --network microservicios-net fullstorydev/grpcurl -plaintext servicio-logistica:50051 list
  docker run --rm --network microservicios-net fullstorydev/grpcurl -plaintext -d '{\"correlation_id\":\"demo\",\"ciudad_destino\":\"Quito\",\"cantidad\":2}' servicio-logistica:50051 logistica.v1.LogisticaService/CotizarEnvio
  ```
* Consultar colas por API: `curl -u ecommerce:ecommerce_pass http://localhost:15672/api/queues`.
* Colección Postman/Bruno: [microservicios_postman_collection.json](microservicios_postman_collection.json) (carpeta *04. Saga orientada a eventos*).

---

## 6. Pruebas experimentales P01–P10

Scripts en [`scripts/saga/`](scripts/saga/). Ejecutar todo (≈ 2 min) y guardar la evidencia:
```powershell
.\scripts\saga\run_all_saga.ps1      # salida en evidencias/ejecucion_p01_p10_saga.txt
```

| Prueba | Script | Qué demuestra |
|---|---|---|
| P01 | `p01_flujo_exitoso.ps1` | Checkout completo, REST Java→Python, gRPC Java→Go, eventos, efectos en las 3 bases, estado COMPLETADO |
| P02 | `p02_consumidor_caido.ps1` | Worker Python detenido: mensajes pendientes en `pagos.solicitudes`, pedidos en PAGO_PENDIENTE |
| P03 | `p03_recuperacion_consumidor.ps1` | Reinicio del worker: cola drenada y Sagas convergen a COMPLETADO (ejecutar después de P02) |
| P04 | `p04_entrega_duplicada.ps1` | Mismo `eventId` reenviado por el outbox y reinyectado en RabbitMQ: sin doble cobro ni doble despacho |
| P05 | `p05_error_transitorio.ps1` | 2 fallos transitorios: reintentos 1/3 y 2/3 por `pagos.solicitudes.retry` y recuperación |
| P06 | `p06_mensaje_no_procesable.ps1` | Mensaje inválido y no-JSON a `pagos.solicitudes.dlq`; un pedido posterior se completa |
| P07 | `p07_saga_compensacion.ps1` | Pago rechazado → stock liberado; envío fallido → stock liberado + reembolso |
| P08 | `p08_caida_broker_outbox.ps1` | RabbitMQ detenido: pedido + outbox PENDIENTE; al volver, despacho y Saga completa con un solo débito |
| P09 | `p09_grpc_java_go.ps1` | Contrato `.proto` con grpcurl, respuesta de Go usada en el total, ciudad sin cobertura → 422 |
| P10 | `p10_fallo_go.ps1` | Go pausado/detenido: deadline → 503, sin pedido ni stock reservado; recuperación al reiniciar |

Resultados, evidencias y conclusiones: [INFORME_PRUEBAS_SAGA.md](INFORME_PRUEBAS_SAGA.md).

> P02 deja el worker detenido y P03 lo reinicia; P08 detiene y reinicia RabbitMQ; P10 pausa, detiene y reinicia Go. `run_all_saga.ps1` los ejecuta en orden y deja el entorno operativo.

---

## 7. Estructura del repositorio (nuevo en este reto)

```
proto/logistica.proto              contrato gRPC compartido (Go servidor / Java cliente)
contratos/eventos.md               contratos de eventos, exchange, colas y bindings
servicio-logistica/                Servicio C (Go): gRPC + consumidor RabbitMQ + logistica_db
servicio-pagos/                    Servicio B (Python/FastAPI): API REST + worker RabbitMQ + pagos_db
servicio-pedidos/.../saga/         Saga: orquestador, outbox, historial, idempotencia
servicio-pedidos/.../messaging/    topología RabbitMQ, publicador confirmado, despachador outbox, listener
servicio-pedidos/.../client/       PagosClient (REST), LogisticaGrpcClient (gRPC), ProductoClient (Feign)
servicio-productos/.../ReservaStock.java   reservas y compensación de inventario
scripts/saga/                      pruebas P01-P10
evidencias/ejecucion_p01_p10_saga.txt      salida real de la suite
```

---

## 8. Contribuciones del equipo

| Integrante | Usuario GitHub | Responsabilidades | Commits / PR relevantes | Tramo del video |
|---|---|---|---|---|
| Said Pinto *(dueño del repo)* | `@SaidJuniorProgrammer` | Infraestructura Docker Compose, arquitectura base, orquestador de la Saga en `servicio-pedidos` (Java), Transactional Outbox con publisher confirms, cliente gRPC con deadline de 2 s y documentación (`README.md`). | `feature/saga-eventos-rabbitmq-grpc` *(pendiente de commit/PR)* | `0:00–1:00`, `5:30–6:30`, `6:30–6:50` |
| Jaen Estalin | _(completar usuario)_ | Servicio de logística en Go (`servicio-logistica`: servidor gRPC + consumidor RabbitMQ), contratos (`proto/logistica.proto`, `contratos/eventos.md`), reserva y liberación idempotente de stock en `servicio-productos` y flujo de compensación de la Saga. | `feature/saga-eventos-rabbitmq-grpc` *(pendiente de commit/PR)* | `1:00–3:00`, `4:15–5:30`, `7:10–7:30` |
| Oscar Gonabay | _(completar usuario)_ | Servicio de pagos en Python/FastAPI (`servicio-pagos`: API REST de billeteras, worker RabbitMQ y reembolsos), topología RabbitMQ (`.retry` con TTL 3 s y `.dlq`), idempotencia de consumidores (`mensajes_procesados`) y pruebas/evidencias (`P01–P10`, `INFORME_PRUEBAS_SAGA.md`). | `feature/saga-eventos-rabbitmq-grpc` *(pendiente de commit/PR)* | `3:00–4:15`, `6:50–7:10` |

## 9. Video demostrativo

* **Enlace del video:** <https://1drv.ms/v/c/b4a4ebd0e9c3a318/IQDGi0FF5wY5TaQKQ1-BwZUoAWRLpPEAmQ_MiJrfvmgMTXA?e=VD1Wdu>
* Guion de la demostración: [GUION_VIDEO_SAGA.md](GUION_VIDEO_SAGA.md)

---

# Anexo A · Taller anterior (Eureka, balanceo y persistencia replicada)

### A.1 Descripción del Sistema

Este proyecto implementa una arquitectura distribuida orientada a microservicios para la gestión de **Catálogo de Productos** y **Procesamiento de Pedidos**, diseñada para garantizar alta disponibilidad, balanceo de carga en capa de aplicación y persistencia replicada con tolerancia a fallos parciales.

### Características Principales:
* **Descubrimiento Dinámico de Servicios:** Implementado con **Spring Cloud Eureka Server**. Las instancias se registran dinámicamente y se resuelven mediante nombres lógicos sin depender de IPs o puertos fijos.
* **Punto Único de Entrada y Balanceo:** **Spring Cloud Gateway** actúa como API Gateway centralizado, integrando **Spring Cloud LoadBalancer** para balancear el tráfico HTTP entre múltiples instancias activas.
* **Comunicación Inter-servicio:** Comunicación síncrona declarativa mediante **Spring Cloud OpenFeign**, consultando el registro de Eureka para validar y descontar inventario en tiempo real.
* **Persistencia Replicada (PostgreSQL Streaming Replication):** Clúster con 1 nodo Primario (Master) y 2 Réplicas de Lectura (Standby) con sincronización mediante WAL (Write-Ahead Logging).
* **Enrutamiento Inteligente de Datos (Spring Boot):** Implementación de `DynamicRoutingDataSource` (extensión de `AbstractRoutingDataSource`) y `LazyConnectionDataSourceProxy`:
  * **Operaciones de Escritura:** Dirigidas al Primario (`postgres-primary`).
  * **Consultas Ordinarias:** Distribuidas equitativamente entre las réplicas (`postgres-replica-1` y `postgres-replica-2`).
  * **Lecturas Críticas (Read-After-Write):** Forzadas al Primario mediante la anotación `@CriticalRead` o la cabecera `X-Critical-Read: true` para garantizar consistencia inmediata y prevenir lectura de datos desactualizados por retraso de replicación.
  * **Tolerancia a Fallos de BD:** Un chequeo cada 2 s excluye la réplica que no responde. Si una consulta no obtiene conexión de una réplica caída aún no detectada, o la conexión se corta a mitad de una lectura ordinaria, la lectura se reintenta en la otra réplica (o en el primario si no queda ninguna), sin devolver error al cliente. Una réplica recuperada solo se reincorpora cuando está en modo standby y su receptor WAL está en `streaming`.
* **Resiliencia HTTP en el Gateway:** Timeout de conexión de 1 s y reintento automático en otra instancia cuando la conexión no llega a establecerse (instancia caída). No se reintenta ante respuestas 5xx, para no duplicar pedidos ni descuentos de stock.
* **Despliegue Contenedorizado:** Orquestación completa y reproducible con **Docker Compose**.

---

### A.2 Diagrama de Arquitectura

```mermaid
flowchart TD
    subgraph Clientes
        C["Cliente HTTP / Postman / Scripts"]
    end

    subgraph Entrada["Capa de Entrada"]
        GW["Spring Cloud Gateway\n(Puerto 8080)"]
    end

    subgraph Registro["Descubrimiento de Servicios"]
        EUR["Eureka Server\n(Puerto 8761)"]
    end

    subgraph Microservicios["Capa de Negocio"]
        direction TB
        subgraph PedidosServ["Servicio Pedidos (Balanceado)"]
            P1["Instancia 1\n(servicio-pedidos-1)"]
            P2["Instancia 2\n(servicio-pedidos-2)"]
        end
        subgraph ProdServ["Servicio Productos"]
            PROD["servicio-productos\n(Puerto 8082)"]
        end
    end

    subgraph Persistencia["Capa de Persistencia Replicada (PostgreSQL 16)"]
        PG_PRI["PostgreSQL Primary (WRITE)\n(pedidos_db & productos_db)"]
        PG_R1["PostgreSQL Replica 1 (READ)\n(Streaming WAL)"]
        PG_R2["PostgreSQL Replica 2 (READ)\n(Streaming WAL)"]
    end

    C -->|Peticiones HTTP| GW
    GW -.->|Consulta Rutas| EUR
    GW -->|lb://servicio-pedidos| P1
    GW -->|lb://servicio-pedidos| P2
    GW -->|lb://servicio-productos| PROD

    P1 -.->|Registro y Heartbeat| EUR
    P2 -.->|Registro y Heartbeat| EUR
    PROD -.->|Registro y Heartbeat| EUR

    P1 -->|OpenFeign lb://servicio-productos| PROD
    P2 -->|OpenFeign lb://servicio-productos| PROD

    PROD -->|Escritura y Lectura| PG_PRI

    P1 -->|Escrituras / Lectura Critica| PG_PRI
    P1 -->|Lecturas Ordinarias| PG_R1
    P1 -->|Lecturas Ordinarias| PG_R2

    P2 -->|Escrituras / Lectura Critica| PG_PRI
    P2 -->|Lecturas Ordinarias| PG_R1
    P2 -->|Lecturas Ordinarias| PG_R2

    PG_PRI ==>|Replicación WAL| PG_R1
    PG_PRI ==>|Replicación WAL| PG_R2
```

---

### A.3 Matriz de Puertos y Componentes

| Contenedor / Servicio | Imagen Base / Runtime | Puerto Host | Puerto Interno | Función |
| :--- | :--- | :--- | :--- | :--- |
| `eureka-server` | Eclipse Temurin 21 (JRE) | `8761` | `8761` | Servidor de Registro y Descubrimiento |
| `api-gateway` | Eclipse Temurin 21 (JRE) | `8080` | `8080` | Punto de entrada, Balanceo HTTP |
| `servicio-productos` | Eclipse Temurin 21 (JRE) | - | `8082` | Catálogo de productos e inventario |
| `servicio-pedidos-1` | Eclipse Temurin 21 (JRE) | - | `8081` | Instancia 1 de Pedidos y Enrutamiento DB |
| `servicio-pedidos-2` | Eclipse Temurin 21 (JRE) | - | `8081` | Instancia 2 de Pedidos y Enrutamiento DB |
| `postgres-primary` | PostgreSQL 16 Alpine | `5440` | `5432` | Base de Datos Primaria (Escrituras) |
| `postgres-replica-1`| PostgreSQL 16 Alpine | `5441` | `5432` | Réplica de Lectura 1 (Standby) |
| `postgres-replica-2`| PostgreSQL 16 Alpine | `5442` | `5432` | Réplica de Lectura 2 (Standby) |

---

### A.4 Requisitos Previos

* **Docker Desktop** (Versión 24+ con Docker Compose v2).
* **PowerShell 7+ o Windows PowerShell** (para ejecución de scripts de prueba).
* No es indispensable tener Java ni Maven instalados localmente, ya que los Dockerfiles utilizan compilación multi-etapa (*multi-stage builds*).

---

### A.5 Instrucciones de Despliegue y Ejecución

### Paso 1: Clonar el Repositorio
```powershell
git clone https://github.com/SaidJuniorProgrammer/-Microservicios.git
cd -Microservicios
```

### Paso 2: Configurar Variables de Entorno
El proyecto cuenta con un archivo `.env.example`. Copiarlo a `.env` si no existe:
```powershell
Copy-Item .env.example .env
```

### Paso 3: Compilar e Iniciar el Clúster
Ejecutar el comando de Docker Compose:
```powershell
docker compose up --build -d
```

### Paso 4: Verificar el Estado de los Contenedores
```powershell
docker compose ps
```
Verifique que los 8 contenedores se encuentren en estado `running` o `healthy`.

### Paso 5: Validar el Panel de Eureka
Abra en el navegador:
[http://localhost:8761](http://localhost:8761)
Debe observar registradas las aplicaciones:
* `API-GATEWAY`
* `SERVICIO-PRODUCTOS`
* `SERVICIO-PEDIDOS` (con 2 instancias activas: `servicio-pedidos-instancia-1` y `servicio-pedidos-instancia-2`).

---

### A.6 Ejecución de Pruebas Experimentales (P01 a P08)

El directorio `scripts/` contiene scripts de PowerShell para automatizar y evidenciar los 8 escenarios obligatorios de la actividad:

```powershell
# Ejecutar todas las pruebas en secuencia:
.\scripts\run_all_tests.ps1

# O ejecutar pruebas individuales:
.\scripts\p01_descubrimiento.ps1        # P01: Registro y descubrimiento dinámico en Eureka
.\scripts\p02_balanceo_http.ps1          # P02: Balanceo de 100 solicitudes HTTP via Gateway
.\scripts\p03_fallo_instancia.ps1        # P03: Tolerancia a fallo y recuperación de microservicio
.\scripts\p04_comunicacion_servicios.ps1 # P04: Comunicación Feign entre microservicios
.\scripts\p05_enrutamiento_db.ps1        # P05: Enrutamiento Primario (Write) vs Réplicas (Read)
.\scripts\p06_fallo_replica.ps1          # P06: Tolerancia a fallo de réplica PostgreSQL
.\scripts\p07_consistencia_lectura.ps1   # P07: Consistencia de lectura crítica inmediata
.\scripts\p08_recuperacion_replica.ps1   # P08: Recuperación y reincorporación de réplica
```

Consulte el documento [INFORME_PRUEBAS.md](INFORME_PRUEBAS.md) para el análisis técnico detallado y las evidencias de cada prueba. La salida completa de una ejecución real de la suite se encuentra en [evidencias/ejecucion_p01_p08.txt](evidencias/ejecucion_p01_p08.txt).

> **Nota:** P06 deja `postgres-replica-1` detenida y P08 la reinicia; ejecútelas en ese orden (o use `run_all_tests.ps1`). Las IPs de los contenedores pueden variar entre equipos.

---

### A.7 Procedimiento de Detención y Limpieza

Para detener el entorno conservando datos:
```powershell
docker compose stop
```

Para reiniciar o destruir los contenedores y volúmenes:
```powershell
docker compose down -v
```

---

### A.8 Colección de Pruebas Postman

En la raíz del proyecto se encuentra el archivo:
[microservicios_postman_collection.json](microservicios_postman_collection.json)
Importe este archivo en Postman o Bruno para probar de forma interactiva todas las operaciones REST documentadas.

---

### A.9 Enlace del Video Demostrativo

* **Enlace de YouTube / Drive:** `https://1drv.ms/v/c/b4a4ebd0e9c3a318/IQANshiIsqnWTqZvr0MuXlA0Ab_EATvtzR5gMqzAxoac7sI?e=CAIa8e`
* **Duración:** 10 minutos y 37 segundos.
* **Participantes:** Oscar Gonabay, Jaen Estalin y Said Pinto.
* Consulte el [GUION_VIDEO.md](GUION_VIDEO.md) para la estructura de la presentación.
