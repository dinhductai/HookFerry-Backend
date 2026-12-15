package io.github.dinhductai.hookferry.ingestion.config;

import io.github.dinhductai.hookferry.contracts.Messaging;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.ExchangeBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The consumer of {@code endpoint.changed} (M1-5): {@code hookferry.config}, declared exactly as Management declares
 * it, and the durable classic queue {@code ingestion.config} bound to it with {@code endpoint.*}. Boot's
 * {@code RabbitAdmin} declares them whenever a connection opens, so Ingestion starts, and accepts webhooks, while
 * RabbitMQ is down.
 *
 * <p>One consumer with a prefetch of 1, manual acknowledgement and no Spring retry: {@link EndpointChangedListener}
 * settles every message itself. If {@code ingestion.config} exists with other arguments, the consumer refuses to start
 * and the queue is left as it is; reconciliation still keeps the replica up to date.
 */
@Configuration(proxyBeanMethods = false)
class EndpointChangedConsumerConfiguration {

    @Bean
    Declarables ingestionConfigDeclarables() {
        TopicExchange config = ExchangeBuilder.topicExchange(Messaging.CONFIG_EXCHANGE)
                .durable(true)
                .build();
        Queue queue = QueueBuilder.durable(Messaging.INGESTION_CONFIG_QUEUE)
                .withArgument("x-queue-type", "classic")
                .build();
        return new Declarables(
                config, queue, BindingBuilder.bind(queue).to(config).with(Messaging.ENDPOINT_MESSAGES_BINDING_KEY));
    }

    @Bean
    SimpleMessageListenerContainer endpointChangedContainer(
            ConnectionFactory connections,
            AmqpAdmin admin,
            EndpointChangedListener listener,
            ConfigReplicaProperties properties) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connections);
        container.setQueueNames(Messaging.INGESTION_CONFIG_QUEUE);
        container.setMessageListener(listener);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setConcurrentConsumers(1);
        container.setMaxConcurrentConsumers(1);
        container.setPrefetchCount(1);
        container.setDefaultRequeueRejected(false);
        container.setAmqpAdmin(admin);
        container.setMismatchedQueuesFatal(true);
        container.setAutoStartup(properties.listening());
        return container;
    }
}
