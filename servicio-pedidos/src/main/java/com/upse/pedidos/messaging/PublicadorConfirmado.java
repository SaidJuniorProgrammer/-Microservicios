package com.upse.pedidos.messaging;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Publicacion con confirmacion explicita: mensaje persistente, mandatory=true y espera
 * del publisher confirm. Un nack, un timeout o un mensaje no enrutable se convierten en
 * excepcion para que el llamador NO lo considere enviado.
 */
@Component
public class PublicadorConfirmado {

    private final RabbitTemplate template;

    public PublicadorConfirmado(RabbitTemplate template) {
        this.template = template;
    }

    public void publicar(String exchange, String routingKey, String json, String messageId,
                         String correlationId, Map<String, Object> headers) {
        MessageProperties props = new MessageProperties();
        props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        props.setMessageId(messageId);
        props.setCorrelationId(correlationId);
        if (headers != null) headers.forEach(props::setHeader);
        publicar(exchange, routingKey, new Message(json.getBytes(StandardCharsets.UTF_8), props));
    }

    public void publicar(String exchange, String routingKey, Message message) {
        CorrelationData cd = new CorrelationData(message.getMessageProperties().getMessageId());
        template.send(exchange, routingKey, message, cd);
        CorrelationData.Confirm confirm;
        try {
            confirm = cd.getFuture().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new PublicacionFallidaException("sin confirmacion del broker: " + e, e);
        }
        if (!confirm.isAck()) {
            throw new PublicacionFallidaException("el broker rechazo la publicacion (nack): " + confirm.getReason(), null);
        }
        if (cd.getReturned() != null) {
            throw new PublicacionFallidaException("mensaje no enrutable: " + cd.getReturned().getReplyText()
                    + " rk=" + cd.getReturned().getRoutingKey(), null);
        }
    }

    public static class PublicacionFallidaException extends RuntimeException {
        public PublicacionFallidaException(String msg, Throwable cause) { super(msg, cause); }
    }
}
