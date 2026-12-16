package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.TestSecrets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.node.ObjectNode;

/** The consumer from published message to stored event, against a real RabbitMQ and a real PostgreSQL. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "hookferry.consumer.auto-startup=true")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class EventAcceptedConsumerIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    private static final String DESTINATION = "http://localhost:8099/test-only-destination-marker";
    private static final Duration WAIT = Duration.ofSeconds(15);

    private static Connection direct;
    private static Channel channel;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private RabbitTemplate rabbit;

    @BeforeAll
    static void connectDirectly() throws Exception {
        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
    }

    @AfterAll
    static void disconnect() throws Exception {
        direct.close();
    }

    @BeforeEach
    void emptyTablesAndDeadLetterQueue() throws Exception {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
        await().atMost(WAIT).until(() -> queueExists(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE));
        channel.queuePurge(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
    }

    @Test
    void storesAValidMessageOnceAndAcknowledgesIt() throws Exception {
        UUID eventId = UUID.randomUUID();

        publish(TestMessages.valid(UUID.randomUUID(), eventId, utf8("{\"order\":42}")));

        await().atMost(WAIT).until(() -> count("delivery_run") == 1);
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L, 0L));
        assertThat(jdbc.sql("select kind, status, attempt_count from delivery_run where event_id = :id")
                        .param("id", eventId)
                        .query()
                        .singleRow())
                .containsEntry("kind", "INITIAL")
                .containsEntry("status", "QUEUED")
                .containsEntry("attempt_count", 0);
        await().atMost(WAIT).until(() -> drained());
    }

    @Test
    void addsNothingWhenTheSameMessageArrivesAgain() throws Exception {
        Message message = TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}"));

        publish(message);
        publish(message);

        await().atMost(WAIT).until(() -> drained() && count("processed_message") == 1);
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L, 0L));
        assertThat(deadLetters()).isZero();
    }

    @Test
    void deadLettersTheSameEventUnderAnotherMessageId() throws Exception {
        UUID eventId = UUID.randomUUID();
        publish(TestMessages.valid(UUID.randomUUID(), eventId, utf8("{}")));
        UUID secondMessageId = UUID.randomUUID();

        publish(TestMessages.valid(secondMessageId, eventId, utf8("{}")));

        await().atMost(WAIT).until(() -> deadLetters() == 1);
        assertThat(counts()).isEqualTo(List.of(1L, 1L, 1L, 0L));
        GetResponse deadLetter = channel.basicGet(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE, true);
        assertThat(deadLetter.getProps().getMessageId()).isEqualTo(secondMessageId.toString());
    }

    @Test
    void deadLettersAKnownMessageIdCarryingAnotherStoredEvent() throws Exception {
        UUID messageA = UUID.randomUUID();
        UUID eventA = UUID.randomUUID();
        UUID eventB = UUID.randomUUID();
        publish(TestMessages.valid(messageA, eventA, utf8("{\"a\":1}")));
        publish(TestMessages.valid(UUID.randomUUID(), eventB, utf8("{\"b\":2}")));
        await().atMost(WAIT).until(() -> count("delivery_run") == 2);

        // Message A's ID, carrying event B exactly as Delivery stored it.
        publish(TestMessages.valid(messageA, eventB, utf8("{\"b\":2}")));

        await().atMost(WAIT).until(() -> deadLetters() == 1 && drained());
        assertThat(counts()).isEqualTo(List.of(2L, 2L, 2L, 0L));
        assertThat(jdbc.sql("select event_id from processed_message where message_id = :id")
                        .param("id", messageA)
                        .query(UUID.class)
                        .single())
                .as("still event A")
                .isEqualTo(eventA);
        GetResponse deadLetter = channel.basicGet(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE, true);
        assertThat(deadLetter.getProps().getMessageId()).isEqualTo(messageA.toString());
    }

    @Test
    void deadLettersAMalformedMessageAndGoesOnWithTheNext() throws Exception {
        UUID malformedId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        publish(TestMessages.message(malformedId, utf8("test-only, not JSON")));
        publish(TestMessages.valid(UUID.randomUUID(), eventId, utf8("{}")));

        await().atMost(WAIT).until(() -> count("event") == 1 && deadLetters() == 1);
        GetResponse deadLetter = channel.basicGet(Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE, true);
        assertThat(deadLetter.getProps().getMessageId()).isEqualTo(malformedId.toString());
        assertThat(deadLetter.getBody()).isEqualTo(utf8("test-only, not JSON"));
        @SuppressWarnings("unchecked")
        Map<String, Object> death = (Map<String, Object>)
                ((List<?>) deadLetter.getProps().getHeaders().get("x-death")).getFirst();
        assertThat(death.get("reason")).hasToString("rejected");
        assertThat(death.get("queue")).hasToString(Messaging.DELIVERY_EVENTS_QUEUE);
        assertThat(jdbc.sql("select count(*) from processed_message where message_id = :id")
                        .param("id", malformedId)
                        .query(Long.class)
                        .single())
                .isZero();
        await().atMost(WAIT).until(() -> drained());
    }

    @Test
    void deadLettersMessagesWhosePropertiesDisagreeWithTheEnvelope() throws Exception {
        Message wrongType = TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}"));
        wrongType.getMessageProperties().setType("event.redelivered");
        Message otherMessageId = TestMessages.valid(UUID.randomUUID(), UUID.randomUUID(), utf8("{}"));
        otherMessageId.getMessageProperties().setMessageId(UUID.randomUUID().toString());
        Message hashMismatch = TestMessages.message(
                UUID.fromString("7a000000-0000-4000-8000-000000000001"),
                TestMessages.envelope(
                        UUID.fromString("7a000000-0000-4000-8000-000000000001"),
                        UUID.randomUUID(),
                        utf8("{}"),
                        e -> ((ObjectNode) e.get("event")).put("bodySha256", "0".repeat(64))));

        publish(wrongType);
        publish(otherMessageId);
        publish(hashMismatch);

        await().atMost(WAIT).until(() -> deadLetters() == 3);
        assertThat(counts()).isEqualTo(List.of(0L, 0L, 0L, 0L));
    }

    @Test
    void storesEmptyBinaryAndTheLargestBodiesExactly() throws Exception {
        byte[] binary = new byte[256];
        for (int i = 0; i < binary.length; i++) {
            binary[i] = (byte) i;
        }
        byte[] largest = new byte[8 * 1024 * 1024];
        new Random(8).nextBytes(largest);
        UUID empty = UUID.randomUUID();
        UUID everyByte = UUID.randomUUID();
        UUID eightMebibytes = UUID.randomUUID();

        publish(TestMessages.valid(UUID.randomUUID(), empty, new byte[0]));
        publish(TestMessages.valid(UUID.randomUUID(), everyByte, binary));
        publish(TestMessages.valid(UUID.randomUUID(), eightMebibytes, largest));

        await().atMost(WAIT).until(() -> count("event") == 3);
        assertThat(body(empty)).isEmpty();
        assertThat(body(everyByte)).isEqualTo(binary);
        assertThat(body(eightMebibytes)).isEqualTo(largest);
        assertThat(jdbc.sql("select headers::text from event where event_id = :id")
                        .param("id", everyByte)
                        .query(String.class)
                        .single())
                .isEqualTo("[[\"Content-Type\", \"application/octet-stream\"], [\"X-Test-Only\", \"first\"],"
                        + " [\"X-Test-Only\", \"second\"]]");
    }

    @Test
    void acceptsFieldsAddedWithinVersionOne() throws Exception {
        UUID messageId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        ObjectNode envelope = TestMessages.envelope(messageId, eventId, utf8("{}"), e -> {
            e.put("addedLater", "test-only");
            ((ObjectNode) e.get("event")).put("addedLaterToo", 1);
        });

        publish(TestMessages.message(messageId, envelope));

        await().atMost(WAIT).until(() -> count("event") == 1);
    }

    @Test
    void snapshotsTheDestinationOnlyWhenTheReplicaHasTheEndpoint() throws Exception {
        UUID withoutReplica = UUID.randomUUID();
        publish(TestMessages.valid(UUID.randomUUID(), withoutReplica, utf8("{}")));
        await().atMost(WAIT).until(() -> count("delivery_run") == 1);
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        UUID withReplica = UUID.randomUUID();

        publish(TestMessages.valid(UUID.randomUUID(), withReplica, utf8("{}")));

        await().atMost(WAIT).until(() -> count("delivery_run") == 2);
        assertThat(destination(withoutReplica)).isNull();
        assertThat(destination(withReplica)).isEqualTo(DESTINATION);
    }

    @Test
    void logsEachMessageWithItsOwnValidCorrelationIdAndNoContent(CapturedOutput output) throws Exception {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        Message invalidHeader = TestMessages.message(UUID.randomUUID(), utf8("{}"));
        invalidHeader.getMessageProperties().setHeader("x-correlation-id", "test only, not valid");

        publish(TestMessages.message(
                UUID.randomUUID(), UUID.randomUUID(), utf8("{\"test-only-body-marker\":1}"), "test-correlation_first"));
        publish(TestMessages.message(UUID.randomUUID(), UUID.randomUUID(), utf8("{}"), "test-correlation_second"));
        publish(invalidHeader);

        await().atMost(WAIT).until(() -> count("event") == 2 && deadLetters() == 1);
        List<String> lines = output.getOut().lines().toList();
        assertThat(lines.stream().filter(line -> line.contains("Event stored")))
                .hasSize(2)
                .anyMatch(line -> line.contains("\"correlationId\":\"test-correlation_first\""))
                .anyMatch(line -> line.contains("\"correlationId\":\"test-correlation_second\""));
        assertThat(lines.stream().filter(line -> line.contains("Message refused")))
                .as("no correlation ID left over from the message before")
                .singleElement()
                .satisfies(line -> assertThat(line).doesNotContain("correlationId"));
        assertThat(output.getOut())
                .doesNotContain("test-only-body-marker", "test-only-destination-marker", "test only, not valid")
                .doesNotContain("X-Test-Only", "q=1&q=2");
    }

    private void publish(Message message) {
        rabbit.send(Messaging.EVENTS_EXCHANGE, "event.accepted", message);
    }

    private boolean drained() throws Exception {
        return TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_QUEUE) == 0;
    }

    private long deadLetters() throws Exception {
        return TestBroker.messages(BROKER, Messaging.DELIVERY_EVENTS_DEAD_LETTER_QUEUE);
    }

    private boolean queueExists(String queue) {
        try {
            TestBroker.messages(BROKER, queue);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private List<Long> counts() {
        return List.of(count("processed_message"), count("event"), count("delivery_run"), count("delivery_attempt"));
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    private byte[] body(UUID eventId) {
        return jdbc.sql("select body from event where event_id = :id")
                .param("id", eventId)
                .query(byte[].class)
                .single();
    }

    private String destination(UUID eventId) {
        return jdbc.sql("select run_id, destination_url from delivery_run where event_id = :id")
                .param("id", eventId)
                .query((row, rowNumber) -> TestSecrets.readRunDestination(
                        row.getObject("run_id", UUID.class), row.getString("destination_url")))
                .optional()
                .orElse(null);
    }
}
