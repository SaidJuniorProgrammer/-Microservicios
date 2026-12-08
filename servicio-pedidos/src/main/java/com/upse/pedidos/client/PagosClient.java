package com.upse.pedidos.client;

import com.upse.pedidos.saga.SagaExceptions.NegocioException;
import com.upse.pedidos.saga.SagaExceptions.ServicioNoDisponibleException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/**
 * Cliente REST sincrono hacia servicio-pagos (Python / FastAPI).
 *
 * Finalidad de negocio: validar, ANTES de reservar inventario, que el cliente tenga una
 * billetera ACTIVA. Es sincrono porque el cliente HTTP necesita la respuesta inmediata
 * (un pedido de un cliente sin medio de pago no debe ni iniciarse). El cobro en si es
 * asincrono (comando PagoSolicitado por RabbitMQ).
 */
@Component
public class PagosClient {

    private static final Logger log = LoggerFactory.getLogger(PagosClient.class);
    private final RestClient rest;

    public PagosClient(@Value("${pagos.url}") String baseUrl,
                       @Value("${pagos.connect-timeout-ms:1000}") int connectTimeout,
                       @Value("${pagos.read-timeout-ms:2000}") int readTimeout) {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(connectTimeout);
        f.setReadTimeout(readTimeout);
        this.rest = RestClient.builder().baseUrl(baseUrl).requestFactory(f).build();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> validarBilletera(String cliente, String correlationId) {
        long t0 = System.currentTimeMillis();
        try {
            Map<String, Object> b = rest.get().uri("/api/pagos/billeteras/{cliente}", cliente)
                    .header("X-Correlation-Id", correlationId)
                    .retrieve().body(Map.class);
            log.info("[SAGA] correlationId={} REST Java->Python GET /api/pagos/billeteras/{} -> estado={} ({} ms)",
                    correlationId, cliente, b == null ? null : b.get("estado"), System.currentTimeMillis() - t0);
            if (b == null || !Boolean.TRUE.equals(b.get("activa"))) {
                throw new NegocioException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "La billetera del cliente " + cliente + " no esta activa (" + (b == null ? "?" : b.get("estado")) + ")");
            }
            return b;
        } catch (HttpClientErrorException.NotFound e) {
            log.info("[SAGA] correlationId={} REST Java->Python: cliente {} sin billetera (404)", correlationId, cliente);
            throw new NegocioException(HttpStatus.UNPROCESSABLE_ENTITY, "El cliente " + cliente + " no tiene billetera registrada en servicio-pagos");
        } catch (RestClientException e) {
            log.warn("[SAGA] correlationId={} REST Java->Python FALLO: {}", correlationId, e.getMessage());
            throw new ServicioNoDisponibleException("servicio-pagos no disponible: " + e.getMessage(), e);
        }
    }
}
