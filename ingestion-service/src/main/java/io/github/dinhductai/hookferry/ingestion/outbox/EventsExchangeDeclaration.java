package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one piece of RabbitMQ topology Ingestion owns: the durable topic exchange the relay publishes to. Delivery
 * declares its own queue and binding (S7); until then no queue takes {@code event.accepted}, and the relay's
 * messages come back as returns.
 *
 * <p>Boot's {@code RabbitAdmin} declares it whenever a connection opens, never at startup, so the service starts
 * while RabbitMQ is down, and a broker that comes back without its data gets the exchange again on reconnect.
 */
@Configuration(proxyBeanMethods = false)
class EventsExchangeDeclaration {

    @Bean
    TopicExchange eventsExchange() {
        return ExchangeBuilder.topicExchange(Messaging.EVENTS_EXCHANGE)
                .durable(true)
                .build();
    }
}
