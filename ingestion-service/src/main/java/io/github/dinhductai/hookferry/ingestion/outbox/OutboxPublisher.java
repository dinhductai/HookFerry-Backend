package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.connection.CorrelationData.Confirm;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes one message and waits for the broker's verdict. A message counts as routed and confirmed only after a
 * positive confirm for it without a return: the mandatory flag makes the broker return a message that no queue takes,
 * and Spring sets the return on the attempt's CorrelationData before it completes the confirm, because the broker
 * sends {@code basic.return} before {@code basic.ack} and the client reads them in that order.
 *
 * <p>It has its own template with the mandatory flag, rather than Boot's, so no setting elsewhere can turn returns
 * off. Call it with no database transaction or connection held: it blocks for up to the confirm timeout.
 */
@Component
class OutboxPublisher {

    private final CachingConnectionFactory connections;
    private final RabbitTemplate rabbit;
    private final long confirmTimeoutMillis;

    OutboxPublisher(CachingConnectionFactory connections, OutboxProperties properties) {
        if (!connections.isPublisherConfirms() || !connections.isPublisherReturns()) {
            throw new IllegalStateException("The outbox relay needs spring.rabbitmq.publisher-confirm-type=correlated"
                    + " and spring.rabbitmq.publisher-returns=true");
        }
        this.connections = connections;
        this.rabbit = new RabbitTemplate(connections);
        this.rabbit.setMandatory(true);
        // Returns are read from each attempt's CorrelationData. Without a callback, Spring would log a warning for
        // every return.
        this.rabbit.setReturnsCallback(returned -> {});
        this.confirmTimeoutMillis = properties.confirmTimeout().toMillis();
    }

    /**
     * Publishes {@code message} to {@code hookferry.events} with the routing key {@code event.accepted}.
     *
     * @throws InterruptedException if the thread is interrupted while waiting for the confirm; the outcome is then
     *     unknown
     */
    PublishOutcome publish(Message message) throws InterruptedException {
        CorrelationData attempt = new CorrelationData(UUID.randomUUID().toString());
        try {
            openConnection();
        } catch (AmqpException e) {
            return PublishOutcome.failed(attempt.getId(), PublishFailure.CONNECTION_FAILED);
        }
        try {
            rabbit.send(Messaging.EVENTS_EXCHANGE, EventAcceptedV1.ROUTING_KEY, message, attempt);
        } catch (AmqpException e) {
            return PublishOutcome.failed(attempt.getId(), PublishFailure.PUBLISH_FAILED);
        }
        return awaitConfirm(attempt);
    }

    /** The shared connection, opened if it is not; RabbitAdmin declares the exchange whenever one opens. */
    private void openConnection() {
        try (Connection ignored = connections.createConnection()) {
            // Closing the shared connection's proxy leaves it open.
        }
    }

    private PublishOutcome awaitConfirm(CorrelationData attempt) throws InterruptedException {
        Confirm confirm;
        try {
            confirm = attempt.getFuture().get(confirmTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return PublishOutcome.failed(attempt.getId(), PublishFailure.TIMEOUT);
        } catch (ExecutionException e) {
            // Spring only ever completes the future with a Confirm.
            return PublishOutcome.failed(attempt.getId(), PublishFailure.UNEXPECTED);
        }
        if (!confirm.ack()) {
            return PublishOutcome.failed(attempt.getId(), PublishFailure.NACKED);
        }
        if (attempt.getReturned() != null) {
            return PublishOutcome.failed(attempt.getId(), PublishFailure.RETURNED);
        }
        return PublishOutcome.routedAndConfirmed(attempt.getId());
    }

    /** The publishes still waiting for a confirm, a late one included. Tests watch it. */
    int unconfirmedCount() {
        return rabbit.getUnconfirmedCount();
    }
}
