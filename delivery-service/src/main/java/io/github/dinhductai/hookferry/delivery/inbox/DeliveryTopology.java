package io.github.dinhductai.hookferry.delivery.inbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Delivery's RabbitMQ topology. Boot's {@code RabbitAdmin} declares it whenever a connection opens, never at startup,
 * so Delivery starts while RabbitMQ is down, and a broker that comes back without its data gets it again.
 *
 * <ul>
 *   <li>{@code hookferry.events}: topic, durable, declared exactly as Ingestion declares it, so the binding works
 *       whichever service starts first.
 *   <li>{@code delivery.events}: bound to it with {@code event.*}; refused messages dead-letter through the direct
 *       exchange {@code hookferry.dlx}, with the routing key {@code delivery.events}, to {@code delivery.events.dlq}.
 * </ul>
 *
 * <p>Both queues are classic and durable (decision P3), the type stated as an argument so that a virtual host whose
 * default queue type is something else changes nothing. A queue that already exists with other arguments is never
 * deleted, purged or declared again; the consumer then refuses to start (see {@code ConsumerConfiguration}).
 */
@Configuration(proxyBeanMethods = false)
class DeliveryTopology {

    private static final String CLASSIC = "classic";

    @Bean
    Declarables deliveryDeclarables() {
        TopicExchange events = ExchangeBuilder.topicExchange(Messaging.EVENTS_EXCHANGE)
                .durable(true)
                .build();
        DirectExchange deadLetters = ExchangeBuilder.directExchange(Messaging.DEAD_LETTER_EXCHANGE)
                .durable(true)
                .build();
        Queue queue = QueueBuilder.durable(Messaging.DELIVERY_EVENTS_QUEUE)
                .withArgument("x-queue-type", CLASSIC)
                .deadLetterExchange(Messaging.DEAD_LETTER_EXCHANGE)
                .deadLetterRoutingKey(Messaging.DELIVERY_EVENTS_QUEUE)
                .build();
        Queue deadLetterQueue = QueueBuilder.durable(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE)
                .withArgument("x-queue-type", CLASSIC)
                .build();
        return new Declarables(
                events,
                deadLetters,
                queue,
                deadLetterQueue,
                BindingBuilder.bind(queue).to(events).with(Messaging.EVENT_MESSAGES_BINDING_KEY),
                BindingBuilder.bind(deadLetterQueue).to(deadLetters).with(Messaging.DELIVERY_EVENTS_QUEUE));
    }
}
