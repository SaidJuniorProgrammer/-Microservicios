package com.upse.pedidos.messaging;

import org.springframework.amqp.core.*;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static com.upse.pedidos.messaging.Mensajeria.*;

/**
 * Topologia propia de servicio-pedidos (la declara RabbitAdmin al conectar):
 * exchange topic ecommerce.events y la cola de respuestas de la Saga con su
 * cola de reintento diferido y su DLQ. Las colas de Python y Go las declaran ellos.
 */
@Configuration
public class RabbitTopologia {

    @Bean
    public Declarables topologiaSaga() {
        TopicExchange exchange = ExchangeBuilder.topicExchange(EXCHANGE).durable(true).build();
        Queue cola = QueueBuilder.durable(COLA_SAGA)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", COLA_SAGA_DLQ)
                .build();
        Queue retry = QueueBuilder.durable(COLA_SAGA_RETRY)
                .withArgument("x-message-ttl", RETRASO_REINTENTO_MS)
                .withArgument("x-dead-letter-exchange", "")
                .withArgument("x-dead-letter-routing-key", COLA_SAGA)
                .build();
        Queue dlq = QueueBuilder.durable(COLA_SAGA_DLQ).build();
        return new Declarables(exchange, cola, retry, dlq,
                BindingBuilder.bind(cola).to(exchange).with("pago.aprobado"),
                BindingBuilder.bind(cola).to(exchange).with("pago.rechazado"),
                BindingBuilder.bind(cola).to(exchange).with("pago.reembolsado"),
                BindingBuilder.bind(cola).to(exchange).with("envio.programado"),
                BindingBuilder.bind(cola).to(exchange).with("envio.fallido"));
    }
}
