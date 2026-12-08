package com.upse.pedidos.saga;

import jakarta.persistence.*;
import java.time.LocalDateTime;

/** Registro de idempotencia del consumidor de la Saga (un eventId se aplica una sola vez). */
@Entity
@Table(name = "mensajes_procesados")
public class MensajeProcesado {
    @Id
    private String eventId;
    @Column(nullable = false)
    private String eventType;
    @Column(nullable = false)
    private String correlationId;
    private String occurredAt;
    @Column(columnDefinition = "text")
    private String payload;
    @Column(nullable = false)
    private LocalDateTime procesadoEn;

    public String getEventId() { return eventId; }
    public String getEventType() { return eventType; }
    public String getCorrelationId() { return correlationId; }
    public String getOccurredAt() { return occurredAt; }
    public String getPayload() { return payload; }
    public LocalDateTime getProcesadoEn() { return procesadoEn; }
}
