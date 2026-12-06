package com.upse.pedidos.client;

import com.upse.logistica.grpc.CotizarEnvioRequest;
import com.upse.logistica.grpc.CotizarEnvioResponse;
import com.upse.logistica.grpc.LogisticaServiceGrpc;
import com.upse.pedidos.saga.SagaExceptions.NegocioException;
import com.upse.pedidos.saga.SagaExceptions.ServicioNoDisponibleException;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Cliente gRPC (stub generado desde proto/logistica.proto) hacia servicio-logistica (Go).
 * Cada llamada lleva un deadline; si Go no responde a tiempo o no esta disponible se lanza
 * ServicioNoDisponibleException (HTTP 503): nunca se devuelve un exito falso.
 */
@Component
public class LogisticaGrpcClient {

    private static final Logger log = LoggerFactory.getLogger(LogisticaGrpcClient.class);

    private final ManagedChannel channel;
    private final LogisticaServiceGrpc.LogisticaServiceBlockingStub stub;
    private final long deadlineMs;

    public LogisticaGrpcClient(@Value("${logistica.grpc.host}") String host,
                               @Value("${logistica.grpc.port}") int port,
                               @Value("${logistica.grpc.deadline-ms:2000}") long deadlineMs) {
        this.channel = ManagedChannelBuilder.forAddress(host, port).usePlaintext().build();
        this.stub = LogisticaServiceGrpc.newBlockingStub(channel);
        this.deadlineMs = deadlineMs;
        log.info("[gRPC] canal hacia {}:{} (deadline {} ms)", host, port, deadlineMs);
    }

    public CotizarEnvioResponse cotizarEnvio(String correlationId, String ciudad, int cantidad) {
        CotizarEnvioRequest req = CotizarEnvioRequest.newBuilder()
                .setCorrelationId(correlationId)
                .setCiudadDestino(ciudad)
                .setCantidad(cantidad)
                .build();
        long t0 = System.currentTimeMillis();
        try {
            CotizarEnvioResponse r = stub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS).cotizarEnvio(req);
            log.info("[SAGA] correlationId={} gRPC Java->Go CotizarEnvio ciudad={} cantidad={} -> cobertura={} costoCentavos={} cotizacionId={} ({} ms)",
                    correlationId, ciudad, cantidad, r.getCobertura(), r.getCostoCentavos(), r.getCotizacionId(), System.currentTimeMillis() - t0);
            return r;
        } catch (StatusRuntimeException e) {
            Status.Code code = e.getStatus().getCode();
            log.warn("[SAGA] correlationId={} gRPC Java->Go CotizarEnvio FALLO status={} ({} ms): {}",
                    correlationId, code, System.currentTimeMillis() - t0, e.getStatus().getDescription());
            if (code == Status.Code.INVALID_ARGUMENT) {
                throw new NegocioException(HttpStatus.BAD_REQUEST, "Cotizacion invalida: " + e.getStatus().getDescription());
            }
            // Fuerza un reintento de conexion inmediato en la proxima llamada (recuperacion tras reiniciar Go)
            channel.resetConnectBackoff();
            throw new ServicioNoDisponibleException("servicio-logistica no disponible (gRPC " + code + ")", e);
        }
    }

    @PreDestroy
    public void cerrar() throws InterruptedException {
        channel.shutdown().awaitTermination(2, TimeUnit.SECONDS);
    }
}
