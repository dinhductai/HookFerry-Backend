package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.contracts.Messaging;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The durable topic exchange the relay publishes {@code endpoint.changed} to. Ingestion and Delivery declare it too,
 * with their queues and bindings; until one binds, the relay's messages come back as returns and wait.
 *
 * <p>Boot's {@code RabbitAdmin} declares it whenever a connection opens, never at startup, so Management starts and
 * its admin API works while RabbitMQ is down.
 */
@Configuration(proxyBeanMethods = false)
class ConfigExchangeDeclaration {

    @Bean
    TopicExchange configExchange() {
        return ExchangeBuilder.topicExchange(Messaging.CONFIG_EXCHANGE)
                .durable(true)
                .build();
    }
}
