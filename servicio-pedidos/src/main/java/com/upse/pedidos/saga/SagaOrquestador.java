package com.upse.pedidos.saga;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.upse.logistica.grpc.CotizarEnvioResponse;
import com.upse.pedidos.client.LogisticaGrpcClient;
import com.upse.pedidos.client.PagosClient;
import com.upse.pedidos.client.ProductoClient;
import com.upse.pedidos.client.dto.ProductoDto;
import com.upse.pedidos.messaging.Mensajeria;
import com.upse.pedidos.model.Pedido;
import com.upse.pedidos.repository.PedidoRepository;
import com.upse.pedidos.saga.SagaExceptions.MensajePermanenteException;
import com.upse.pedidos.saga.SagaExceptions.NegocioException;
import com.upse.pedidos.saga.SagaExceptions.ServicioNoDisponibleException;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Orquestador de la Saga "checkout de pedido" (servicio-pedidos es el coordinador).
 *
 * Paso 1 (sincrono): validar billetera (REST -> Python), cotizar envio (gRPC -> Go) y
 *                    reservar stock (Feign -> servicio-productos).
 * Paso 2 (asincrono): cobro -> comando PagoSolicitado (outbox) / PagoAprobado|PagoRechazado.
 * Paso 3 (asincrono): despacho -> comando EnvioSolicitado (outbox) / EnvioProgramado|EnvioFallido.
 * Compensaciones: liberar la reserva de stock; reembolsar el pago (ReembolsoSolicitado).
 */
@Service
public class SagaOrquestador {

    private static final Logger log = LoggerFactory.getLogger(SagaOrquestador.class);

    private final PedidoRepository pedidos;
    private final OutboxEventoRepository outbox;
    private final MensajeProcesadoRepository procesados;
    private final SagaPasoRepository historial;
    private final ProductoClient productoClient;
    private final PagosClient pagosClient;
    private final LogisticaGrpcClient logisticaClient;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    public SagaOrquestador(PedidoRepository pedidos, OutboxEventoRepository outbox, MensajeProcesadoRepository procesados,
                           SagaPasoRepository historial, ProductoClient productoClient, PagosClient pagosClient,
                           LogisticaGrpcClient logisticaClient, PlatformTransactionManager txManager, ObjectMapper mapper) {
        this.pedidos = pedidos;
        this.outbox = outbox;
        this.procesados = procesados;
        this.historial = historial;
        this.productoClient = productoClient;
        this.pagosClient = pagosClient;
        this.logisticaClient = logisticaClient;
        this.tx = new TransactionTemplate(txManager);
        this.mapper = mapper;
    }

    public record CheckoutRequest(String cliente, String productoCodigo, Integer cantidad, String ciudadDestino) {}

    // =====================================================================
    // Inicio de la Saga (HTTP POST /api/pedidos/checkout)
    // =====================================================================
    public Pedido iniciarCheckout(CheckoutRequest req) {
        if (req.cliente() == null || req.cliente().isBlank() || req.productoCodigo() == null
                || req.cantidad() == null || req.cantidad() <= 0 || req.ciudadDestino() == null || req.ciudadDestino().isBlank()) {
            throw new NegocioException(HttpStatus.BAD_REQUEST, "cliente, productoCodigo, cantidad>0 y ciudadDestino son obligatorios");
        }
        String numero = "PED-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        log.info("[SAGA] correlationId={} INICIO checkout cliente={} producto={} cantidad={} ciudad={}",
                numero, req.cliente(), req.productoCodigo(), req.cantidad(), req.ciudadDestino());

        // 1) REST Java -> Python: el cliente debe tener billetera activa
        pagosClient.validarBilletera(req.cliente(), numero);

        // 2) gRPC Java -> Go: cobertura y costo del envio (se usa en el total del pedido)
        CotizarEnvioResponse cot = logisticaClient.cotizarEnvio(numero, req.ciudadDestino(), req.cantidad());
        if (!cot.getCobertura()) {
            throw new NegocioException(HttpStatus.UNPROCESSABLE_ENTITY, cot.getMensaje());
        }

        // 3) Feign -> servicio-productos: precio y reserva de stock (transaccion local de productos)
        ProductoDto producto;
        try {
            producto = productoClient.obtenerPorCodigo(req.productoCodigo());
            productoClient.reservarStock(req.productoCodigo(), req.cantidad(), numero);
        } catch (FeignException.NotFound e) {
            throw new NegocioException(HttpStatus.NOT_FOUND, "El producto " + req.productoCodigo() + " no existe");
        } catch (FeignException.Conflict e) {
            throw new NegocioException(HttpStatus.CONFLICT, "Stock insuficiente para " + req.productoCodigo());
        } catch (FeignException e) {
            throw new ServicioNoDisponibleException("servicio-productos no disponible: " + e.getMessage(), e);
        }
        log.info("[SAGA] correlationId={} paso 1 OK: stock reservado ({} x {})", numero, req.cantidad(), req.productoCodigo());

        BigDecimal costoEnvio = BigDecimal.valueOf(cot.getCostoCentavos()).movePointLeft(2);
        BigDecimal subtotal = producto.getPrecio().multiply(BigDecimal.valueOf(req.cantidad()));
        BigDecimal total = subtotal.add(costoEnvio).setScale(2, RoundingMode.HALF_UP);

        // 4) Transaccion local: pedido + historial + evento PagoSolicitado en el OUTBOX (atomico)
        try {
            Pedido guardado = tx.execute(status -> {
                Pedido p = new Pedido();
                p.setNumeroPedido(numero);
                p.setCliente(req.cliente());
                p.setProductoCodigo(req.productoCodigo());
                p.setProductoNombre(producto.getNombre());
                p.setCantidad(req.cantidad());
                p.setPrecioUnitario(producto.getPrecio());
                p.setCostoEnvio(costoEnvio);
                p.setPrecioTotal(total);
                p.setCiudadDestino(req.ciudadDestino().trim().toUpperCase());
                p.setCotizacionId(cot.getCotizacionId());
                p.setEstado(EstadoSaga.PAGO_PENDIENTE);
                p.setFechaCreacion(LocalDateTime.now());
                p.setFechaActualizacion(LocalDateTime.now());
                p.setInstanciaProcesamiento(instancia());
                pedidos.save(p);
                historial.save(new SagaPaso(numero, null, EstadoSaga.PAGO_PENDIENTE, "HTTP POST /api/pedidos/checkout", null,
                        "stock reservado; cotizacion " + cot.getCotizacionId() + " envio $" + costoEnvio));
                encolar(numero, "PagoSolicitado", Mensajeria.RK_PAGO_SOLICITADO, Map.of(
                        "numeroPedido", numero,
                        "cliente", req.cliente(),
                        "montoCentavos", total.movePointRight(2).longValueExact()));
                return p;
            });
            log.info("[SAGA] correlationId={} estado={} total=${} (pedido + outbox PagoSolicitado en la misma transaccion)",
                    numero, EstadoSaga.PAGO_PENDIENTE, total);
            return guardado;
        } catch (RuntimeException e) {
            // La transaccion local fallo despues de reservar stock: compensacion inmediata.
            log.error("[SAGA] correlationId={} fallo al persistir el pedido ({}); liberando reserva", numero, e.getMessage());
            try {
                productoClient.liberarReserva(numero, "fallo al registrar el pedido");
            } catch (Exception ex) {
                log.error("[SAGA] correlationId={} no se pudo liberar la reserva: {}", numero, ex.getMessage());
            }
            throw e;
        }
    }

    // =====================================================================
    // Respuestas asincronas (consumidor de pedidos.saga)
    // =====================================================================

    /** Aplica una respuesta en UNA transaccion local. Devuelve false si era un duplicado. */
    public boolean procesarRespuesta(JsonNode env) {
        String eventId = texto(env, "eventId");
        String tipo = texto(env, "eventType");
        String corr = texto(env, "correlationId");
        JsonNode payload = env.get("payload");
        if (eventId == null || tipo == null || corr == null || payload == null || !payload.isObject()) {
            throw new MensajePermanenteException("sobre invalido: faltan eventId, eventType, correlationId o payload");
        }
        String numero = payload.path("numeroPedido").asText(null);
        if (numero == null) {
            throw new MensajePermanenteException("payload sin numeroPedido");
        }

        Boolean aplicado = tx.execute(status -> {
            int nuevo = procesados.registrarSiNuevo(eventId, tipo, corr, texto(env, "occurredAt"), payload.toString());
            if (nuevo == 0) {
                return false;
            }
            Pedido p = pedidos.bloquearPorNumero(numero)
                    .orElseThrow(() -> new MensajePermanenteException("no existe el pedido " + numero));
            switch (tipo) {
                case "PagoAprobado" -> onPagoAprobado(p, eventId, payload);
                case "PagoRechazado" -> onPagoRechazado(p, eventId, payload);
                case "EnvioProgramado" -> onEnvioProgramado(p, eventId, payload);
                case "EnvioFallido" -> onEnvioFallido(p, eventId, payload);
                case "PagoReembolsado" -> onPagoReembolsado(p, eventId, payload);
                default -> throw new MensajePermanenteException("tipo de evento no soportado: " + tipo);
            }
            return true;
        });
        return Boolean.TRUE.equals(aplicado);
    }

    private void onPagoAprobado(Pedido p, String eventId, JsonNode pl) {
        if (!esperado(p, EstadoSaga.PAGO_PENDIENTE, "PagoAprobado")) return;
        p.setPagoId(pl.path("pagoId").asText(null));
        transicion(p, EstadoSaga.ENVIO_PENDIENTE, "evento PagoAprobado", eventId, "pago " + p.getPagoId() + " aprobado");
        // Paso 3: comando de despacho al servicio Go, mediante el outbox
        encolar(p.getNumeroPedido(), "EnvioSolicitado", Mensajeria.RK_ENVIO_SOLICITADO, Map.of(
                "numeroPedido", p.getNumeroPedido(),
                "ciudadDestino", p.getCiudadDestino(),
                "cantidad", p.getCantidad(),
                "cotizacionId", p.getCotizacionId() == null ? "" : p.getCotizacionId()));
    }

    private void onPagoRechazado(Pedido p, String eventId, JsonNode pl) {
        if (!esperado(p, EstadoSaga.PAGO_PENDIENTE, "PagoRechazado")) return;
        String motivo = "pago rechazado: " + pl.path("motivo").asText("sin motivo");
        p.setPagoId(pl.path("pagoId").asText(null));
        // COMPENSACION: liberar la reserva de inventario (efecto real y persistente en productos_db)
        liberarStock(p, motivo);
        p.setMotivo(motivo);
        transicion(p, EstadoSaga.CANCELADO_COMPENSADO, "evento PagoRechazado", eventId, motivo + "; reserva de stock liberada");
    }

    private void onEnvioProgramado(Pedido p, String eventId, JsonNode pl) {
        if (!esperado(p, EstadoSaga.ENVIO_PENDIENTE, "EnvioProgramado")) return;
        p.setNumeroGuia(pl.path("numeroGuia").asText(null));
        transicion(p, EstadoSaga.COMPLETADO, "evento EnvioProgramado", eventId,
                "guia " + p.getNumeroGuia() + ", entrega estimada " + pl.path("fechaEstimada").asText());
    }

    private void onEnvioFallido(Pedido p, String eventId, JsonNode pl) {
        if (!esperado(p, EstadoSaga.ENVIO_PENDIENTE, "EnvioFallido")) return;
        String motivo = "envio fallido: " + pl.path("motivo").asText("sin motivo");
        // COMPENSACIONES: liberar stock (sincrono) y solicitar el reembolso del pago (asincrono, outbox)
        liberarStock(p, motivo);
        p.setMotivo(motivo);
        transicion(p, EstadoSaga.COMPENSANDO, "evento EnvioFallido", eventId, motivo + "; stock liberado; reembolso solicitado");
        encolar(p.getNumeroPedido(), "ReembolsoSolicitado", Mensajeria.RK_REEMBOLSO_SOLICITADO, Map.of(
                "numeroPedido", p.getNumeroPedido(),
                "motivo", motivo));
    }

    private void onPagoReembolsado(Pedido p, String eventId, JsonNode pl) {
        if (!esperado(p, EstadoSaga.COMPENSANDO, "PagoReembolsado")) return;
        transicion(p, EstadoSaga.CANCELADO_COMPENSADO, "evento PagoReembolsado", eventId,
                "reembolso de " + pl.path("montoCentavos").asLong() + " centavos (pago " + pl.path("pagoId").asText() + ")");
    }

    // =====================================================================
    // Utilidades
    // =====================================================================

    private boolean esperado(Pedido p, String estadoEsperado, String evento) {
        if (estadoEsperado.equals(p.getEstado())) return true;
        log.warn("[SAGA] correlationId={} {} ignorado: el pedido esta en {} (se esperaba {})",
                p.getNumeroPedido(), evento, p.getEstado(), estadoEsperado);
        return false;
    }

    private void liberarStock(Pedido p, String motivo) {
        try {
            productoClient.liberarReserva(p.getNumeroPedido(), motivo);
            log.info("[SAGA] correlationId={} COMPENSACION: reserva de stock liberada", p.getNumeroPedido());
        } catch (FeignException.NotFound e) {
            log.warn("[SAGA] correlationId={} COMPENSACION: no habia reserva que liberar", p.getNumeroPedido());
        } catch (FeignException e) {
            // Transitorio: se revierte la transaccion local y el mensaje se reintenta
            throw new ServicioNoDisponibleException("no se pudo liberar el stock (servicio-productos): " + e.getMessage(), e);
        }
    }

    private void transicion(Pedido p, String nuevo, String disparador, String eventId, String detalle) {
        String anterior = p.getEstado();
        p.setEstado(nuevo);
        p.setFechaActualizacion(LocalDateTime.now());
        pedidos.save(p);
        historial.save(new SagaPaso(p.getNumeroPedido(), anterior, nuevo, disparador, eventId, detalle));
        log.info("[SAGA] correlationId={} eventId={} TRANSICION {} -> {} ({})", p.getNumeroPedido(), eventId, anterior, nuevo, detalle);
    }

    /** Guarda un evento en el outbox; debe llamarse dentro de la transaccion del cambio de estado. */
    private void encolar(String correlationId, String tipo, String routingKey, Map<String, Object> payload) {
        String eventId = UUID.randomUUID().toString();
        Map<String, Object> sobre = new LinkedHashMap<>();
        sobre.put("eventId", eventId);
        sobre.put("eventType", tipo);
        sobre.put("occurredAt", Instant.now().toString());
        sobre.put("correlationId", correlationId);
        sobre.put("source", "servicio-pedidos");
        sobre.put("payload", payload);
        try {
            outbox.save(new OutboxEvento(eventId, tipo, routingKey, correlationId, mapper.writeValueAsString(sobre)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        log.info("[OUTBOX] correlationId={} eventId={} {} registrado como PENDIENTE (rk={})", correlationId, eventId, tipo, routingKey);
    }

    private static String texto(JsonNode n, String campo) {
        JsonNode v = n.get(campo);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String instancia() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "servicio-pedidos";
        }
    }
}
