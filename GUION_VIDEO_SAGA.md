# Guion del video demostrativo (5 a 8 minutos)
## Más allá de REST: sistema distribuido orientado a eventos

* **Universidad Estatal Península de Santa Elena (UPSE)** · Aplicaciones Distribuidas
* **Integrantes:** Said Pinto · Oscar Gonabay · Jaen Estalin
* **Duración objetivo:** 7 min 30 s (máximo permitido: 8 min)

> **Requisitos del video según la actividad:** demostración sobre el sistema **en ejecución**. **Los tres integrantes
> hablan, se identifican y explican una contribución propia.** Narración propia y logs legibles.
> Las pruebas que no se muestran aquí tienen su evidencia en el repositorio (`INFORME_PRUEBAS_SAGA.md`).

---

### Reparto de tiempos

| Tiempo | Sección | Presenta | Pantalla |
|---|---|---|---|
| 0:00 – 1:00 | 1. Equipo, dominio y arquitectura | Said Pinto | README (diagrama) + `docker compose ps` |
| 1:00 – 3:00 | 2. Flujo exitoso: REST Java→Python, gRPC Java→Go y eventos RabbitMQ | Jaen Estalin | Terminal (P01, P09) + RabbitMQ Management |
| 3:00 – 4:15 | 3. Consumidor caído, recuperación y DLQ | Oscar Gonabay | Terminal (P02, P03, P06) + RabbitMQ Management |
| 4:15 – 5:30 | 4. Saga y compensación | Jaen Estalin | Terminal (P07) |
| 5:30 – 6:30 | 5. Outbox con el broker caído y fallo de Go | Said Pinto | Terminal (P08, P10) |
| 6:30 – 7:30 | 6. Conclusiones, limitaciones y contribuciones | Los tres (≈20 s cada uno) | README sección 8 |

> El reparto por secciones coincide con la tabla de contribuciones de la sección 8 del `README.md`. Recuerden reflejar
> esta misma división al hacer los commits en la rama para que coincida con el informe PDF y con lo que dice cada uno en el cierre.

---

### Preparación antes de grabar (no se graba)

```powershell
docker compose down -v                 # entorno limpio (borra los datos de prueba)
docker compose up --build -d
docker compose ps                      # esperar los 12 contenedores en running/healthy (~1 min)
.\scripts\saga\run_all_saga.ps1        # ensayo completo: debe terminar con P01..P10 en OK
```

* Abrir en el navegador: README en GitHub (diagrama), <http://localhost:15672> (RabbitMQ, pestaña **Queues**) y <http://localhost:8761> (Eureka).
* Terminal con letra grande (zoom 130–150 %), fondo oscuro, una pestaña por script.
* Los scripts tardan: P08 ≈ 30 s y P10 ≈ 15 s. Si hace falta, recorten las esperas en la edición, **sin cortar los resultados `[OK]`**.

---

### Guion detallado

#### 0:00 – 1:00 · Equipo, dominio y arquitectura (Said Pinto)

**Pantalla:** diagrama de la sección 2 del README → terminal con `docker compose ps`.

> *"Buenas, profesor. Somos el equipo de Said Pinto, Oscar Gonabay y Jaen Estalin. Yo soy Said Pinto. Este reto
> continúa nuestro proyecto de comercio electrónico: ahora el checkout de un pedido es un proceso distribuido de
> tres pasos: reservar inventario, cobrar y programar el envío.*
>
> *Participan tres lenguajes. En Java, el servicio de pedidos coordina el proceso como una Saga orquestada, y el
> servicio de productos maneja el inventario. En Python con FastAPI está el servicio de pagos, y en Go el de
> logística. Eureka y el Gateway se mantienen para Java; Python y Go se encuentran por nombre de servicio de
> Docker Compose.*
>
> *Usamos tres tipos de comunicación: REST de Java a Python para validar la billetera del cliente, gRPC de Java a
> Go para cotizar el envío, y RabbitMQ para el cobro, el despacho y el reembolso. Cada servicio tiene su propia base
> de datos y nadie escribe en la de otro. Aquí se ven los 12 contenedores levantados."*

---

#### 1:00 – 3:00 · Flujo exitoso: REST, gRPC y eventos (Jaen Estalin)

**Pantalla:** `.\scripts\saga\p01_flujo_exitoso.ps1` → RabbitMQ Management (pestaña *Exchanges* → `ecommerce.events` → *Bindings*) → `.\scripts\saga\p09_grpc_java_go.ps1` (solo la parte de grpcurl).

> *"Soy Jaen Estalin. Ejecutamos un checkout por el Gateway. La respuesta es un 202 Accepted: el pedido se
> aceptó, pero el cobro y el envío continúan de forma asíncrona.*
>
> *Antes de aceptar el pedido ocurrieron tres llamadas síncronas. Primero, REST de Java a Python: el cliente tiene
> una billetera activa. Segundo, gRPC de Java a Go: hay cobertura en Santa Elena y el envío cuesta 3 dólares, que se
> suman al total. Tercero, se reservó el stock en el servicio de productos.*
>
> *Después vienen los eventos. Java guardó el pedido y el evento PagoSolicitado en la misma transacción, en la
> tabla outbox; un despachador lo publicó en RabbitMQ. Python lo consumió, cobró y respondió PagoAprobado. Java pasó
> a ENVIO_PENDIENTE y publicó EnvioSolicitado; Go programó el despacho y respondió EnvioProgramado. Estado final:
> COMPLETADO.*
>
> *En el historial se ven las transiciones, y en los logs de los tres servicios aparece el mismo correlationId,
> que es el número de pedido.*
>
> **[RabbitMQ]** *Este es el exchange topic `ecommerce.events`, con una cola por consumidor: `pagos.solicitudes`
> para Python, `logistica.envios` para Go y `pedidos.saga` para Java. Cada una tiene su cola de reintento y su DLQ.*
>
> **[grpcurl]** *Aquí está el contrato gRPC: el archivo `.proto` define `CotizarEnvio`. Con grpcurl lo invocamos
> directamente y vemos la respuesta del servidor Go."*

---

#### 3:00 – 4:15 · Consumidor caído, recuperación y DLQ (Oscar Gonabay)

**Pantalla:** `.\scripts\saga\p02_consumidor_caido.ps1` → RabbitMQ Queues (`pagos.solicitudes` con mensajes *Ready* y 0 consumidores) → `.\scripts\saga\p03_recuperacion_consumidor.ps1` → `.\scripts\saga\p06_mensaje_no_procesable.ps1`.

> *"Soy Oscar Gonabay. Detenemos el consumidor de pagos y creamos dos pedidos. El checkout sigue funcionando,
> porque no espera al consumidor. En RabbitMQ se ve la cola con 2 mensajes y cero consumidores, y los pedidos
> quedan en PAGO_PENDIENTE: un estado intermedio guardado en la base.*
>
> *Reiniciamos el consumidor: procesa los mensajes pendientes, la cola queda en cero y los dos pedidos llegan a
> COMPLETADO. Eso es consistencia eventual.*
>
> *Ahora enviamos dos mensajes que nunca se van a poder procesar: un pago con monto negativo y un texto que no es
> JSON. No se reintentan: van directo a la DLQ con el motivo del error en una cabecera. El pedido normal que
> enviamos justo después se completa, así que la cola no se bloquea. Para los errores temporales sí hay
> reintentos, como máximo tres y con 3 segundos entre cada uno; eso está en la prueba P05 del informe.*
>
> *Además, si el mismo mensaje llega dos veces con el mismo eventId, el consumidor lo detecta en su tabla de
> mensajes procesados y no cobra dos veces; eso es la prueba P04."*

---

#### 4:15 – 5:30 · Saga y compensación (Jaen Estalin)

**Pantalla:** `.\scripts\saga\p07_saga_compensacion.ps1`.

> *"Ahora forzamos fallos después de un paso ya confirmado. Primer caso: un cliente sin saldo suficiente. El
> stock ya estaba reservado, el pago se rechaza y el orquestador compensa liberando la reserva: el stock vuelve a
> su valor inicial, la reserva queda LIBERADA en la base de productos y el pedido termina en
> CANCELADO_COMPENSADO.*
>
> *Segundo caso: el pago se aprueba, pero Loja no tiene cupo de despacho y Go responde EnvioFallido. Aquí hay dos
> compensaciones: liberar el stock y pedir el reembolso por RabbitMQ. Python devuelve el dinero; se ven el débito y
> el reembolso en los movimientos de la billetera, y el saldo queda igual que al inicio.*
>
> *Una Saga no es una transacción global: son transacciones locales con compensaciones que cambian datos reales."*

---

#### 5:30 – 6:30 · Outbox con el broker caído y fallo de Go (Said Pinto)

**Pantalla:** `.\scripts\saga\p08_caida_broker_outbox.ps1` → `.\scripts\saga\p10_fallo_go.ps1`.

> *"Detenemos RabbitMQ y hacemos un pedido. Se acepta igual, porque el pedido y el evento se guardan en la misma
> transacción. El evento queda PENDIENTE en el outbox, con el error de conexión registrado. Al reiniciar el broker,
> el despachador lo publica, lo marca como enviado solo cuando RabbitMQ lo confirma, y la Saga termina con un solo
> cobro. Si el proceso cayera después de publicar y antes de marcarlo, el evento se volvería a publicar con el mismo
> eventId, y la idempotencia evita el duplicado.*
>
> *Por último, congelamos y luego detenemos el servicio Go. La llamada gRPC tiene un deadline de 2 segundos:
> respondemos 503 en 2 segundos, sin crear el pedido ni reservar stock, es decir, sin un éxito falso. Al reiniciar
> Go, el checkout vuelve a funcionar."*

---

#### 6:30 – 7:30 · Conclusiones, limitaciones y contribuciones (los tres)

**Pantalla:** README, secciones 4 (*Límites y garantías*) y 8 (*Contribuciones*).

**Said Pinto (6:30 – 6:50, ≈20 s):**
> *"Como conclusión: REST y gRPC necesitan que el otro servicio esté activo en ese momento, y por eso tienen
> timeout y deadline; la mensajería permite que un consumidor caiga sin detener el proceso. Mi contribución fue
> administrar el repositorio y la infraestructura en Docker Compose, implementar el orquestador de la Saga y el
> patrón Transactional Outbox en `servicio-pedidos` con Java, además de la integración cliente gRPC con deadline de 2 segundos."*

**Oscar Gonabay (6:50 – 7:10, ≈20 s):**
> *"Una limitación: RabbitMQ y el outbox entregan al menos una vez, no exactamente una vez; la protección real
> está en la idempotencia de cada consumidor. Y un mensaje que agota sus reintentos queda en la DLQ y se reprocesa
> manualmente. Mi contribución fue desarrollar el servicio de pagos en Python con FastAPI y su worker independiente,
> configurar las colas de reintentos y DLQ en RabbitMQ, asegurar la idempotencia en consumidores y ejecutar las pruebas de resiliencia."*

**Jaen Estalin (7:10 – 7:30, ≈20 s):**
> *"Un problema nuevo que encontramos: al detener RabbitMQ, el worker de Python terminaba porque el nombre del
> broker dejaba de resolverse. Lo corregimos con reconexión y política de reinicio. Mi contribución fue implementar el
> servicio de logística en Go con el servidor gRPC y su consumidor de eventos, definir los contratos `.proto` y de eventos,
> y programar la reserva y liberación compensatoria de inventario en `servicio-productos`. Gracias, profesor."*

---

### Checklist antes de subir a YouTube

- [ ] Duración entre 5:00 y 8:00.
- [ ] Se escucha la voz de los tres integrantes y cada uno dice su nombre.
- [ ] Cada uno explica una contribución propia que coincide con la tabla del PDF y con sus commits.
- [ ] Se ven en ejecución: REST Java→Python, eventos en RabbitMQ, gRPC Java→Go, consumidor recuperado, DLQ, compensación, y outbox o fallo de Go.
- [ ] Los `[OK]` y los logs se leen con claridad (zoom).
- [ ] Video **público o no listado** (no privado); enlace en el README (sección 9) y en el PDF, con los tramos de cada integrante.
