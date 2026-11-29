package io.github.dinhductai.hookferry.ingestion.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.ingestion.TestBroker;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Each outcome of a publish, against a real RabbitMQ: the broker confirms, returns and refuses the messages itself. A
 * paused container stands in for a broker that stops answering.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"hookferry.outbox.confirm-timeout=1s", "spring.rabbitmq.channel-rpc-timeout=1s"})
@Testcontainers
class OutboxPublisherIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    private static final String QUEUE = "delivery.events";
    private static final String REFUSING_QUEUE = "test-only.refusing";
    private static final byte[] BODY = "{\"test-only\":true}".getBytes(StandardCharsets.UTF_8);

    private static Connection direct;
    private static Channel channel;

    @Autowired
    private OutboxPublisher publisher;

    @BeforeAll
    static void connectDirectly() throws Exception {
        direct = TestBroker.directConnection(BROKER);
    }

    @AfterAll
    static void disconnect() throws Exception {
        direct.close();
    }

    @BeforeEach
    void noQueues() throws Exception {
        if (!direct.isOpen()) {
            direct = TestBroker.directConnection(BROKER);
        }
        if (channel == null || !channel.isOpen()) {
            channel = direct.createChannel();
        }
        channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);
        channel.queueDelete(QUEUE);
        channel.queueDelete(REFUSING_QUEUE);
    }

    @Test
    void confirmsAMessageRoutedToADurableQueueWithTheContractsProperties() throws Exception {
        bindDurableQueue();
        UUID messageId = UUID.randomUUID();

        PublishOutcome outcome = publisher.publish(message(messageId, OutboxFixtures.TRACEPARENT));

        assertThat(outcome.dispatched()).isTrue();
        assertThat(outcome.failure()).isNull();
        GetResponse delivered = channel.basicGet(QUEUE, true);
        assertThat(delivered.getBody()).isEqualTo(BODY);
        assertThat(delivered.getEnvelope().getExchange()).isEqualTo("hookferry.events");
        assertThat(delivered.getEnvelope().getRoutingKey()).isEqualTo("event.accepted");
        AMQP.BasicProperties properties = delivered.getProps();
        assertThat(properties.getMessageId()).isEqualTo(messageId.toString());
        assertThat(properties.getType()).isEqualTo("event.accepted");
        assertThat(properties.getContentType()).isEqualTo("application/json");
        assertThat(properties.getDeliveryMode()).as("persistent").isEqualTo(2);
        assertThat(properties.getPriority()).isZero();
        assertThat(properties.getContentEncoding()).isNull();
        assertThat(properties.getCorrelationId()).isNull();
        assertThat(properties.getReplyTo()).isNull();
        assertThat(properties.getExpiration()).isNull();
        assertThat(properties.getTimestamp()).isNull();
        assertThat(properties.getUserId()).isNull();
        assertThat(properties.getAppId()).isNull();
        Map<String, Object> headers = properties.getHeaders();
        assertThat(headers)
                .containsOnlyKeys(
                        "x-correlation-id",
                        "traceparent",
                        "spring_returned_message_correlation",
                        "spring_listener_return_correlation");
        assertThat(headers.get("x-correlation-id")).hasToString("test-correlation_1");
        assertThat(headers.get("traceparent")).hasToString(OutboxFixtures.TRACEPARENT);
        assertThat(headers.get("spring_returned_message_correlation")).hasToString(outcome.attemptId());
    }

    @Test
    void reportsReturnedForAPositiveConfirmWhenNoQueueTakesTheMessage() throws Exception {
        PublishOutcome outcome = publisher.publish(message(UUID.randomUUID(), null));

        assertThat(outcome.failure()).isEqualTo(PublishFailure.RETURNED);
        assertThat(outcome.dispatched()).isFalse();
    }

    @Test
    void reportsNackedWhenTheBrokerRefusesTheMessage() throws Exception {
        // A full queue that refuses new messages makes RabbitMQ answer the publish with basic.nack.
        channel.queueDeclare(
                REFUSING_QUEUE, true, false, false, Map.of("x-max-length", 0, "x-overflow", "reject-publish"));
        channel.queueBind(REFUSING_QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");

        PublishOutcome outcome = publisher.publish(message(UUID.randomUUID(), null));

        assertThat(outcome.failure()).isEqualTo(PublishFailure.NACKED);
    }

    @Test
    void reportsNackedWhenTheExchangeIsMissing() throws Exception {
        channel.exchangeDelete(Messaging.EVENTS_EXCHANGE);

        PublishOutcome outcome = publisher.publish(message(UUID.randomUUID(), null));

        // RabbitMQ closes the channel (404), and Spring completes the pending confirm negatively.
        assertThat(outcome.failure()).isEqualTo(PublishFailure.NACKED);
    }

    @Test
    void keepsTheMessageIdAndUsesANewAttemptIdOnEveryPublish() throws Exception {
        bindDurableQueue();
        UUID messageId = UUID.randomUUID();

        PublishOutcome first = publisher.publish(message(messageId, null));
        PublishOutcome second = publisher.publish(message(messageId, null));

        assertThat(first.dispatched()).isTrue();
        assertThat(second.dispatched()).isTrue();
        assertThat(first.attemptId()).isNotEqualTo(second.attemptId());
        AMQP.BasicProperties firstCopy = channel.basicGet(QUEUE, true).getProps();
        AMQP.BasicProperties secondCopy = channel.basicGet(QUEUE, true).getProps();
        assertThat(firstCopy.getMessageId()).isEqualTo(messageId.toString());
        assertThat(secondCopy.getMessageId()).isEqualTo(messageId.toString());
        assertThat(firstCopy.getHeaders().get("spring_returned_message_correlation"))
                .hasToString(first.attemptId());
        assertThat(secondCopy.getHeaders().get("spring_returned_message_correlation"))
                .hasToString(second.attemptId());
    }

    @Test
    void timesOutWithoutAConfirmAndALateConfirmChangesNoOtherAttempt() throws Exception {
        bindDurableQueue();
        UUID messageId = UUID.randomUUID();
        assertThat(publisher.publish(message(UUID.randomUUID(), null)).dispatched())
                .as("connection and channel open")
                .isTrue();
        channel.queuePurge(QUEUE);

        TestBroker.pause(BROKER);
        PublishOutcome timedOut;
        try {
            timedOut = publisher.publish(message(messageId, null));
            assertThat(publisher.unconfirmedCount())
                    .as("its confirm is still due")
                    .isEqualTo(1);
        } finally {
            TestBroker.unpause(BROKER);
        }

        assertThat(timedOut.failure()).isEqualTo(PublishFailure.TIMEOUT);
        await().atMost(Duration.ofSeconds(10)).until(() -> publisher.unconfirmedCount() == 0);
        assertThat(channel.messageCount(QUEUE))
                .as("the broker kept the timed-out message")
                .isEqualTo(1);
        PublishOutcome next = publisher.publish(message(messageId, null));
        assertThat(next.dispatched()).isTrue();
        assertThat(channel.messageCount(QUEUE))
                .as("the same message twice: at least once")
                .isEqualTo(2);
    }

    @Test
    void aLateReturnAfterATimeoutDoesNotReachTheNextAttempt() throws Exception {
        assertThat(publisher.publish(message(UUID.randomUUID(), null)).failure())
                .as("connection and channel open")
                .isEqualTo(PublishFailure.RETURNED);
        UUID messageId = UUID.randomUUID();

        TestBroker.pause(BROKER);
        PublishOutcome timedOut;
        try {
            timedOut = publisher.publish(message(messageId, null));
        } finally {
            TestBroker.unpause(BROKER);
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> publisher.unconfirmedCount() == 0);
        bindDurableQueue();
        PublishOutcome next = publisher.publish(message(messageId, null));

        assertThat(timedOut.failure()).isEqualTo(PublishFailure.TIMEOUT);
        assertThat(next.dispatched())
                .as("the first attempt's late return is not this attempt's")
                .isTrue();
    }

    @Test
    void reportsPublishFailedWhenNoChannelCanBeOpenedOnAnOpenConnection() throws Exception {
        bindDurableQueue();
        assertThat(publisher.publish(message(UUID.randomUUID(), null)).dispatched())
                .as("connection and channel open")
                .isTrue();

        TestBroker.pause(BROKER);
        PublishOutcome timedOut;
        PublishOutcome noChannel;
        try {
            timedOut = publisher.publish(message(UUID.randomUUID(), null));
            // The only cached channel still waits for its confirm, so this publish needs a new channel, and the
            // paused broker never answers the request to open one.
            noChannel = publisher.publish(message(UUID.randomUUID(), null));
        } finally {
            TestBroker.unpause(BROKER);
        }

        assertThat(timedOut.failure()).isEqualTo(PublishFailure.TIMEOUT);
        assertThat(noChannel.failure()).isEqualTo(PublishFailure.PUBLISH_FAILED);
    }

    @Test
    void reportsConnectionFailedWhileTheBrokerIsStoppedThenPublishesAgain() throws Exception {
        bindDurableQueue();

        TestBroker.stopBrokerApp(BROKER);
        PublishOutcome whileStopped;
        try {
            whileStopped = publisher.publish(message(UUID.randomUUID(), null));
        } finally {
            TestBroker.startBrokerApp(BROKER);
        }
        reconnectDirectly();
        PublishOutcome afterStart = publisher.publish(message(UUID.randomUUID(), null));

        assertThat(whileStopped.failure()).isEqualTo(PublishFailure.CONNECTION_FAILED);
        assertThat(afterStart.dispatched()).isTrue();
    }

    private static void reconnectDirectly() throws Exception {
        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
    }

    private static void bindDurableQueue() throws Exception {
        channel.queueDeclare(QUEUE, true, false, false, null);
        channel.queueBind(QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");
    }

    private static Message message(UUID messageId, String traceparent) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(messageId.toString());
        properties.setType("event.accepted");
        properties.setContentType("application/json");
        properties.setHeader("x-correlation-id", "test-correlation_1");
        if (traceparent != null) {
            properties.setHeader("traceparent", traceparent);
        }
        return new Message(BODY, properties);
    }
}
