package com.upse.pedidos.controller;

import com.upse.pedidos.config.CriticalRead;
import com.upse.pedidos.model.Pedido;
import com.upse.pedidos.repository.PedidoRepository;
import com.upse.pedidos.saga.*;
import com.upse.pedidos.saga.SagaExceptions.NegocioException;
import com.upse.pedidos.saga.SagaExceptions.ServicioNoDisponibleException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Endpoints de la Saga de checkout. Se exponen por el Gateway bajo /api/pedidos/**.
 */
@RestController
@RequestMapping("/api/pedidos")
public class SagaController {

    private final SagaOrquestador orquestador;
    private final SagaConsultas consultas;

    public SagaController(SagaOrquestador orquestador, SagaConsultas consultas) {
        this.orquestador = orquestador;
        this.consultas = consultas;
    }

    /** Inicia la Saga. Responde 202: el pago y el envio se completan de forma asincrona. */
    @PostMapping("/checkout")
    public ResponseEntity<?> checkout(@RequestBody SagaOrquestador.CheckoutRequest req) {
        try {
            Pedido p = orquestador.iniciarCheckout(req);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("numeroPedido", p.getNumeroPedido());
            body.put("estado", p.getEstado());
            body.put("precioTotal", p.getPrecioTotal());
            body.put("costoEnvio", p.getCostoEnvio());
            body.put("cotizacionId", p.getCotizacionId());
            body.put("consultarEstado", "/api/pedidos/" + p.getNumeroPedido() + "/saga");
            return ResponseEntity.status(HttpStatus.ACCEPTED).header("X-Correlation-Id", p.getNumeroPedido()).body(body);
        } catch (NegocioException e) {
            return ResponseEntity.status(e.getStatus()).body(Map.of("error", e.getMessage()));
        } catch (ServicioNoDisponibleException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "error", e.getMessage(),
                    "detalle", "No se creo el pedido ni se reservo stock; puede reintentar la solicitud."));
        }
    }

    /** Estado persistido de la Saga: pedido, historial de transiciones, outbox y mensajes procesados. */
    @GetMapping("/{numeroPedido}/saga")
    public ResponseEntity<?> estadoSaga(@PathVariable String numeroPedido) {
        Map<String, Object> r = consultas.estado(numeroPedido);
        return r == null
                ? ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "Pedido no encontrado: " + numeroPedido))
                : ResponseEntity.ok(r);
    }

    @GetMapping("/outbox")
    public List<OutboxEvento> outbox(@RequestParam(required = false) String estado) {
        return consultas.outbox(estado);
    }

    /**
     * Simula "el evento se publico pero el proceso cayo antes de marcarlo ENVIADO":
     * vuelve a dejarlo PENDIENTE para que el despachador lo publique otra vez con el
     * MISMO eventId (prueba de entrega duplicada P04).
     */
    @PostMapping("/outbox/{eventId}/reenviar")
    public ResponseEntity<?> reenviar(@PathVariable String eventId) {
        OutboxEvento ev = consultas.marcarPendiente(eventId);
        return ev == null
                ? ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "evento no encontrado"))
                : ResponseEntity.ok(Map.of("eventId", ev.getId(), "eventType", ev.getEventType(), "estado", ev.getEstado()));
    }

    @org.springframework.stereotype.Service
    public static class SagaConsultas {
        private final PedidoRepository pedidos;
        private final SagaPasoRepository historial;
        private final OutboxEventoRepository outbox;
        private final MensajeProcesadoRepository procesados;

        public SagaConsultas(PedidoRepository pedidos, SagaPasoRepository historial,
                             OutboxEventoRepository outbox, MensajeProcesadoRepository procesados) {
            this.pedidos = pedidos;
            this.historial = historial;
            this.outbox = outbox;
            this.procesados = procesados;
        }

        // Lectura critica (forzada al PRIMARY): el estado de la Saga cambia continuamente
        @CriticalRead
        @Transactional(readOnly = true)
        public Map<String, Object> estado(String numero) {
            return pedidos.findByNumeroPedido(numero).map(p -> {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("pedido", p);
                r.put("historial", historial.findByNumeroPedidoOrderById(numero));
                r.put("outbox", outbox.findByCorrelationIdOrderByCreadoEn(numero));
                r.put("mensajesProcesados", procesados.findByCorrelationIdOrderByProcesadoEn(numero));
                return r;
            }).orElse(null);
        }

        @CriticalRead
        @Transactional(readOnly = true)
        public List<OutboxEvento> outbox(String estado) {
            return estado == null ? outbox.findTop50ByOrderByCreadoEnDesc() : outbox.findTop50ByEstadoOrderByCreadoEnDesc(estado);
        }

        @Transactional
        public OutboxEvento marcarPendiente(String eventId) {
            return outbox.findById(eventId).map(ev -> {
                ev.marcarPendiente();
                return outbox.save(ev);
            }).orElse(null);
        }
    }
}
