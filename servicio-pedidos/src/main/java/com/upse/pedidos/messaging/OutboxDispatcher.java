package com.upse.pedidos.messaging;

import com.upse.pedidos.saga.OutboxEvento;
import com.upse.pedidos.saga.OutboxEventoRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Proceso de despacho del Transactional Outbox.
 *
 * Cada segundo toma (FOR UPDATE SKIP LOCKED) los eventos PENDIENTES, los publica con
 * confirmacion del broker y SOLO entonces los marca ENVIADO. Si RabbitMQ no esta
 * disponible, el evento queda PENDIENTE y se reintenta en la siguiente ronda.
 *
 * Si el proceso cae DESPUES de publicar y ANTES de confirmar la transaccion, el evento
 * sigue PENDIENTE y se vuelve a publicar con el MISMO eventId: entrega "al menos una vez".
 * Los consumidores descartan el duplicado por eventId (tabla mensajes_procesados).
 */
@Component
public class OutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcher.class);

    private final OutboxEventoRepository repo;
    private final PublicadorConfirmado publicador;
    private final TransactionTemplate tx;
    private final int lote;
    private volatile boolean brokerCaido = false;

    public OutboxDispatcher(OutboxEventoRepository repo, PublicadorConfirmado publicador,
                            PlatformTransactionManager txManager, @Value("${outbox.lote:20}") int lote) {
        this.repo = repo;
        this.publicador = publicador;
        this.tx = new TransactionTemplate(txManager);
        this.lote = lote;
    }

    @Scheduled(fixedDelayString = "${outbox.intervalo-ms:1000}", initialDelay = 5000)
    public void despachar() {
        try {
            tx.executeWithoutResult(status -> {
                List<OutboxEvento> pendientes = repo.bloquearPendientes(lote);
                for (OutboxEvento ev : pendientes) {
                    try {
                        publicador.publicar(Mensajeria.EXCHANGE, ev.getRoutingKey(), ev.getPayload(), ev.getId(), ev.getCorrelationId(), null);
                        ev.marcarEnviado();
                        repo.save(ev);
                        if (brokerCaido) {
                            brokerCaido = false;
                            log.warn("[OUTBOX] RabbitMQ disponible de nuevo: reanudando el despacho de eventos pendientes");
                        }
                        log.info("[OUTBOX] correlationId={} eventId={} {} PUBLICADO y confirmado (rk={}, intento {})",
                                ev.getCorrelationId(), ev.getId(), ev.getEventType(), ev.getRoutingKey(), ev.getIntentos());
                    } catch (Exception e) {
                        ev.registrarFallo(e.getMessage());
                        repo.save(ev);
                        if (!brokerCaido || ev.getIntentos() % 10 == 1) {
                            log.warn("[OUTBOX] correlationId={} eventId={} {} sigue PENDIENTE (intento {}): {}",
                                    ev.getCorrelationId(), ev.getId(), ev.getEventType(), ev.getIntentos(), e.getMessage());
                        }
                        brokerCaido = true;
                        break; // el broker no responde: no insistir con el resto del lote en esta ronda
                    }
                }
            });
        } catch (Exception e) {
            log.warn("[OUTBOX] ronda de despacho abortada: {}", e.getMessage());
        }
    }
}
