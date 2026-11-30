package io.github.dinhductai.hookferry.delivery.inbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The one consumer of {@code delivery.events}: manual acknowledgement, no Spring retry, {@link EventAcceptedListener}
 * settles every message itself.
 *
 * <p>If {@code delivery.events} already exists with other arguments, for example declared by hand without its
 * dead-letter settings, the consumer refuses to start ({@code mismatchedQueuesFatal}): the queue is never deleted,
 * purged or declared again, nothing is consumed from it, and nothing is lost. With RabbitMQ reachable at startup the
 * service then fails to start; otherwise the consumer keeps failing to start each time it reconnects. The README
 * describes the recovery.
 */
@Configuration(proxyBeanMethods = false)
class ConsumerConfiguration {

    @Bean
    SimpleMessageListenerContainer eventAcceptedContainer(
            ConnectionFactory connections,
            AmqpAdmin admin,
            EventAcceptedListener listener,
            ConsumerProperties properties) {
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connections);
        container.setQueueNames(Messaging.DELIVERY_EVENTS_QUEUE);
        container.setMessageListener(listener);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setConcurrentConsumers(1);
        container.setMaxConcurrentConsumers(1);
        container.setPrefetchCount(properties.prefetch());
        container.setDefaultRequeueRejected(false);
        container.setAmqpAdmin(admin);
        container.setMismatchedQueuesFatal(true);
        container.setAutoStartup(properties.autoStartup());
        return container;
    }

    @Bean
    RetryPause retryPause() {
        return Thread::sleep;
    }
}
