package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.config.EndpointChangedV1;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes one message and waits for the broker's verdict, like Ingestion's outbox publisher: it counts as published
 * only after a positive confirm without a return. Its own template sets the mandatory flag. Call it with no database
 * transaction held: it blocks for up to the confirm timeout.
 */
@Component
class ChangePublisher {

    private final CachingConnectionFactory connections;
    private final RabbitTemplate rabbit;
    private final long confirmTimeoutMillis;

    ChangePublisher(CachingConnectionFactory connections, NotificationProperties properties) {
        if (!connections.isPublisherConfirms() || !connections.isPublisherReturns()) {
            throw new IllegalStateException("The endpoint.changed relay needs spring.rabbitmq.publisher-confirm-type"
                    + "=correlated and spring.rabbitmq.publisher-returns=true");
        }
        this.connections = connections;
        this.rabbit = new RabbitTemplate(connections);
        this.rabbit.setMandatory(true);
        // Returns are read from each attempt's CorrelationData; without a callback Spring would log every one.
        this.rabbit.setReturnsCallback(returned -> {});
        this.confirmTimeoutMillis = properties.confirmTimeout().toMillis();
    }

    /**
     * @return {@code null} once routed and confirmed, otherwise why not
     * @throws InterruptedException if interrupted while waiting for the confirm; the outcome is then unknown
     */
    @Nullable PublishFailure publish(Message message) throws InterruptedException {
        CorrelationData attempt = new CorrelationData(UUID.randomUUID().toString());
        try (Connection ignored = connections.createConnection()) {
            // Opens the shared connection if it is not; closing the proxy leaves it open.
        } catch (AmqpException e) {
            return PublishFailure.CONNECTION_FAILED;
        }
        try {
            rabbit.send(Messaging.CONFIG_EXCHANGE, EndpointChangedV1.ROUTING_KEY, message, attempt);
        } catch (AmqpException e) {
            return PublishFailure.PUBLISH_FAILED;
        }
        Confirm confirm;
        try {
            confirm = attempt.getFuture().get(confirmTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return PublishFailure.TIMEOUT;
        } catch (ExecutionException e) {
            return PublishFailure.UNEXPECTED;
        }
        if (!confirm.ack()) {
            return PublishFailure.NACKED;
        }
        return attempt.getReturned() == null ? null : PublishFailure.RETURNED;
    }
}
