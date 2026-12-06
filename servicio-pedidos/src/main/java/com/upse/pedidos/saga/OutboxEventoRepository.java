package com.upse.pedidos.saga;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface OutboxEventoRepository extends JpaRepository<OutboxEvento, String> {

    /**
     * Toma un lote de eventos pendientes bloqueandolos. SKIP LOCKED evita que las dos
     * instancias de servicio-pedidos publiquen a la vez el mismo evento.
     */
    @Query(value = "SELECT * FROM outbox_eventos WHERE estado = 'PENDIENTE' ORDER BY creado_en LIMIT :lote FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<OutboxEvento> bloquearPendientes(@Param("lote") int lote);

    List<OutboxEvento> findByCorrelationIdOrderByCreadoEn(String correlationId);

    List<OutboxEvento> findTop50ByEstadoOrderByCreadoEnDesc(String estado);

    List<OutboxEvento> findTop50ByOrderByCreadoEnDesc();
}
