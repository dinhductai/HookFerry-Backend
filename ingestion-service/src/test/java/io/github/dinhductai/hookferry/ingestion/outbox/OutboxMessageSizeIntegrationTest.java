package io.github.dinhductai.hookferry.ingestion.outbox;

import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.messageIdOf;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.outboxRow;
import static org.assertj.core.api.Assertions.assertThat;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.ingestion.TestBroker;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.config.MutableClock;
import io.github.dinhductai.hookferry.ingestion.intake.ReceivedHeader;
import io.github.dinhductai.hookferry.ingestion.intake.ReceivedWebhook;
import io.github.dinhductai.hookferry.ingestion.intake.WebhookIntake;
import io.github.dinhductai.hookferry.ingestion.outbox.OutboxRelay.RelayRun;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The largest webhook Ingestion accepts fits in one RabbitMQ message, against the real broker of the Compose image and
 * its default message size limit. A record too large for the broker, as one accepted under an earlier, larger body
 * limit could be, stays PENDING and never becomes DISPATCHED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class OutboxMessageSizeIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    @TestConfiguration
    static class TestClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(T0);
        }
    }

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final String QUEUE = "delivery.events";
    private static final int BROKER_MAX_MESSAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SUPPORTED_BODY_BYTES = 8 * 1024 * 1024;
    /** Tomcat's limit on the request line and headers together: server.max-http-request-header-size, 8 KB. */
    private static final int MAX_REQUEST_HEAD_BYTES = 8 * 1024;

    private static Connection direct;
    private static Channel channel;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private WebhookIntake intake;

    @Autowired
    private MutableClock clock;

    @BeforeAll
    static void bindTheQueue() throws Exception {
        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
        channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);
        channel.queueDeclare(QUEUE, true, false, false, null);
        channel.queueBind(QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");
    }

    @AfterAll
    static void disconnect() throws Exception {
        direct.close();
    }

    @BeforeEach
    void emptyOutboxAndQueue() throws Exception {
        clock.set(T0);
        jdbc.sql("truncate outbox_message, intake_event").update();
        if (!channel.isOpen()) {
            channel = direct.createChannel();
        }
        channel.queuePurge(QUEUE);
    }

    @Test
    void theBrokerOfTheComposeImageTakesMessagesUpToSixteenMebibytes() throws Exception {
        ExecResult result =
                BROKER.execInContainer("rabbitmqctl", "eval", "application:get_env(rabbit, max_message_size).");

        assertThat(result.getStdout().strip()).isEqualTo("{ok," + BROKER_MAX_MESSAGE_BYTES + "}");
    }

    @Test
    void dispatchesTheLargestSupportedBodyWithTheLargestRequestHead() throws Exception {
        byte[] body = new byte[MAX_SUPPORTED_BODY_BYTES];
        new Random(8).nextBytes(body);
        UUID messageId = messageIdOf(jdbc, intake.accept(webhookWithTheLargestHead(body)));

        RelayRun run = relay.runOnce();

        assertThat(run).isEqualTo(new RelayRun(1, 0, false));
        assertThat(outboxRow(jdbc, messageId)).containsEntry("status", "DISPATCHED");
        GetResponse delivered = channel.basicGet(QUEUE, true);
        // Base64 makes 8 MiB 11,184,812 bytes; the request head at most doubles in JSON; the rest is under 1 KiB.
        assertThat(delivered.getBody().length)
                .isLessThan(11_184_812 + 2 * MAX_REQUEST_HEAD_BYTES + 1024)
                .isLessThan(BROKER_MAX_MESSAGE_BYTES);
        String bodyBase64 = ContractSchema.parse(delivered.getBody())
                .get("event")
                .get("bodyBase64")
                .stringValue();
        assertThat(Base64.getDecoder().decode(bodyBase64)).isEqualTo(body);
    }

    @Test
    void keepsARecordTooLargeForTheBrokerPendingWithoutBlockingTheOthers() throws Exception {
        // 13 MiB is about 17.3 MiB in base64: over the broker's limit. Ingestion no longer accepts such a body, but a
        // record accepted under an earlier, larger limit may still wait in the outbox.
        UUID oversized = messageIdOf(jdbc, intake.accept(webhook(new byte[13 * 1024 * 1024], List.of(), null)));
        clock.set(T0.plusMillis(1));
        UUID small = messageIdOf(jdbc, intake.accept(webhook("{}".getBytes(StandardCharsets.UTF_8), List.of(), null)));

        RelayRun first = relay.runOnce();
        clock.set(T0.plusSeconds(2));
        RelayRun second = relay.runOnce();

        assertThat(first).as("refused, and the next record still goes").isEqualTo(new RelayRun(1, 1, false));
        assertThat(second).isEqualTo(new RelayRun(0, 1, false));
        assertThat(outboxRow(jdbc, oversized))
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 2)
                .containsEntry("last_error", "NACKED");
        assertThat(outboxRow(jdbc, small)).containsEntry("status", "DISPATCHED");
        assertThat(channel.messageCount(QUEUE)).as("only the small one").isEqualTo(1);
    }

    /** A request head of 8 KiB, almost all of it in characters that JSON writes as two bytes. */
    private ReceivedWebhook webhookWithTheLargestHead(byte[] body) {
        String requestLine =
                "POST /hooks/test-only-size-token-0123456789-abcdefghijkl?q=" + "a".repeat(1024) + " HTTP/1.1\r\n";
        List<ReceivedHeader> headers = new ArrayList<>();
        headers.add(new ReceivedHeader("Content-Type", "application/octet-stream"));
        int headBytes = requestLine.length() + "Content-Type: application/octet-stream\r\n".length() + 2;
        int i = 0;
        while (headBytes + 1000 <= MAX_REQUEST_HEAD_BYTES) {
            String name = "X-Test-Only-" + i++;
            String value = "\"\\é".repeat(320);
            headers.add(new ReceivedHeader(name, value));
            headBytes += name.length() + 2 + value.length() + 2;
        }
        return webhook(body, headers, "q=" + "a".repeat(1024));
    }

    private ReceivedWebhook webhook(byte[] body, List<ReceivedHeader> headers, String queryString) {
        return new ReceivedWebhook(
                OutboxFixtures.ENDPOINT,
                clock.instant(),
                "test-correlation_size",
                "203.0.113.7",
                queryString,
                headers,
                "application/octet-stream",
                body,
                OutboxFixtures.TRACEPARENT);
    }
}
