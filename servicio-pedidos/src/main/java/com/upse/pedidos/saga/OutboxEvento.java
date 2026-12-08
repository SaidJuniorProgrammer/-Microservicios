package com.upse.pedidos.saga;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/**
 * Transactional Outbox: el evento se guarda en la MISMA transaccion que el cambio del
 * pedido. El OutboxDispatcher lo publica y lo marca ENVIADO tras la confirmacion del broker.
 */
@Entity
@Table(name = "outbox_eventos", indexes = @Index(name = "idx_outbox_estado", columnList = "estado, creadoEn"))
public class OutboxEvento {

    /** eventId del mensaje (UUID). */
    @Id
    private String id;

    @Column(nullable = false)
    private String eventType;

    @Column(nullable = false)
    private String routingKey;

    @Column(nullable = false)
    private String correlationId;

    /** Sobre JSON completo que se publica. */
    @Column(nullable = false, columnDefinition = "text")
    private String payload;

    /** PENDIENTE | ENVIADO */
    @Column(nullable = false)
    private String estado;

    @Column(nullable = false)
    private int intentos;

    @Column(length = 500)
    private String ultimoError;

    @Column(nullable = false)
    private LocalDateTime creadoEn;

    private LocalDateTime enviadoEn;

    public OutboxEvento() {}

    public OutboxEvento(String id, String eventType, String routingKey, String correlationId, String payload) {
        this.id = id;
        this.eventType = eventType;
        this.routingKey = routingKey;
        this.correlationId = correlationId;
        this.payload = payload;
        this.estado = "PENDIENTE";
        this.creadoEn = LocalDateTime.now();
    }

    public void marcarEnviado() {
        this.estado = "ENVIADO";
        this.enviadoEn = LocalDateTime.now();
        this.intentos++;
        this.ultimoError = null;
    }

    public void registrarFallo(String error) {
        this.intentos++;
        this.ultimoError = error == null ? null : error.substring(0, Math.min(error.length(), 500));
    }

    public void marcarPendiente() {
        this.estado = "PENDIENTE";
        this.enviadoEn = null;
    }

    public String getId() { return id; }
    public String getEventType() { return eventType; }
    public String getRoutingKey() { return routingKey; }
    public String getCorrelationId() { return correlationId; }
    public String getPayload() { return payload; }
    public String getEstado() { return estado; }
    public int getIntentos() { return intentos; }
    public String getUltimoError() { return ultimoError; }
    public LocalDateTime getCreadoEn() { return creadoEn; }
    public LocalDateTime getEnviadoEn() { return enviadoEn; }
}
