package com.upse.pedidos.saga;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/** Historial persistido de transiciones de la Saga (auditoria y consulta de estado). */
@Entity
@Table(name = "saga_historial", indexes = @Index(name = "idx_saga_pedido", columnList = "numeroPedido"))
public class SagaPaso {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String numeroPedido;
    private String estadoAnterior;
    @Column(nullable = false)
    private String estadoNuevo;
    /** Causa de la transicion: comando HTTP o evento recibido. */
    @Column(nullable = false)
    private String disparador;
    private String eventId;
    @Column(length = 500)
    private String detalle;
    @Column(nullable = false)
    private LocalDateTime fecha;

    public SagaPaso() {}

    public SagaPaso(String numeroPedido, String estadoAnterior, String estadoNuevo, String disparador, String eventId, String detalle) {
        this.numeroPedido = numeroPedido;
        this.estadoAnterior = estadoAnterior;
        this.estadoNuevo = estadoNuevo;
        this.disparador = disparador;
        this.eventId = eventId;
        this.detalle = detalle == null ? null : detalle.substring(0, Math.min(detalle.length(), 500));
        this.fecha = LocalDateTime.now();
    }

    public Long getId() { return id; }
    public String getNumeroPedido() { return numeroPedido; }
    public String getEstadoAnterior() { return estadoAnterior; }
    public String getEstadoNuevo() { return estadoNuevo; }
    public String getDisparador() { return disparador; }
    public String getEventId() { return eventId; }
    public String getDetalle() { return detalle; }
    public LocalDateTime getFecha() { return fecha; }
}
