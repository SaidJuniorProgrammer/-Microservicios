package com.upse.pedidos.saga;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface MensajeProcesadoRepository extends JpaRepository<MensajeProcesado, String> {

    /** Devuelve 1 si el eventId es nuevo, 0 si ya se habia procesado (entrega duplicada). */
    @Modifying
    @Query(value = "INSERT INTO mensajes_procesados (event_id, event_type, correlation_id, occurred_at, payload, procesado_en) " +
            "VALUES (:eventId, :eventType, :correlationId, :occurredAt, :payload, now()) ON CONFLICT (event_id) DO NOTHING",
            nativeQuery = true)
    int registrarSiNuevo(@Param("eventId") String eventId, @Param("eventType") String eventType,
                         @Param("correlationId") String correlationId, @Param("occurredAt") String occurredAt,
                         @Param("payload") String payload);

    List<MensajeProcesado> findByCorrelationIdOrderByProcesadoEn(String correlationId);
}
