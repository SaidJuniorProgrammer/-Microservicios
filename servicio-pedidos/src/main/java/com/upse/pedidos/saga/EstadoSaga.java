package com.upse.pedidos.saga;

/**
 * Estados del pedido dentro de la Saga orquestada por servicio-pedidos.
 *
 * <pre>
 *  PAGO_PENDIENTE --PagoAprobado--> ENVIO_PENDIENTE --EnvioProgramado--> COMPLETADO
 *        |                                |
 *  PagoRechazado                    EnvioFallido
 *  (libera stock)                   (libera stock + ReembolsoSolicitado)
 *        v                                v
 *  CANCELADO_COMPENSADO  <--PagoReembolsado-- COMPENSANDO
 * </pre>
 */
public final class EstadoSaga {
    public static final String PAGO_PENDIENTE = "PAGO_PENDIENTE";
    public static final String ENVIO_PENDIENTE = "ENVIO_PENDIENTE";
    public static final String COMPLETADO = "COMPLETADO";
    public static final String COMPENSANDO = "COMPENSANDO";
    public static final String CANCELADO_COMPENSADO = "CANCELADO_COMPENSADO";

    private EstadoSaga() {}
}
