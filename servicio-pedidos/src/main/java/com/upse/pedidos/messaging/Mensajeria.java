package com.upse.pedidos.messaging;

/** Nombres de la topologia RabbitMQ (ver contratos/eventos.md). */
public final class Mensajeria {
    public static final String EXCHANGE = "ecommerce.events";
    public static final String COLA_SAGA = "pedidos.saga";
    public static final String COLA_SAGA_RETRY = COLA_SAGA + ".retry";
    public static final String COLA_SAGA_DLQ = COLA_SAGA + ".dlq";
    public static final int MAX_REINTENTOS = 3;
    public static final int RETRASO_REINTENTO_MS = 3000;
    public static final String HEADER_REINTENTOS = "x-retry-count";

    public static final String RK_PAGO_SOLICITADO = "pago.solicitado";
    public static final String RK_REEMBOLSO_SOLICITADO = "pago.reembolso.solicitado";
    public static final String RK_ENVIO_SOLICITADO = "envio.solicitado";

    private Mensajeria() {}
}
