package com.upse.pedidos.saga;

import org.springframework.http.HttpStatus;

public final class SagaExceptions {
    private SagaExceptions() {}

    /** Regla de negocio incumplida: se responde al cliente con el codigo indicado. */
    public static class NegocioException extends RuntimeException {
        private final HttpStatus status;
        public NegocioException(HttpStatus status, String msg) { super(msg); this.status = status; }
        public HttpStatus getStatus() { return status; }
    }

    /** Dependencia sincrona (REST/gRPC/Feign) no disponible: 503, nunca exito falso. */
    public static class ServicioNoDisponibleException extends RuntimeException {
        public ServicioNoDisponibleException(String msg, Throwable cause) { super(msg, cause); }
    }

    /** Mensaje que nunca podra procesarse (contrato invalido, pedido inexistente) -> DLQ. */
    public static class MensajePermanenteException extends RuntimeException {
        public MensajePermanenteException(String msg) { super(msg); }
    }
}
