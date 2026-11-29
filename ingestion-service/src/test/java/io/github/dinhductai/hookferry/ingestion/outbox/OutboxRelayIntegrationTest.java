package io.github.dinhductai.hookferry.ingestion.outbox;

import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.messageIdOf;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.nextAttemptAt;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.outboxRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.GetResponse;
import com.zaxxer.hikari.HikariDataSource;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.ingestion.TestBroker;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.config.MutableClock;
import io.github.dinhductai.hookferry.ingestion.intake.ReceivedHeader;
import io.github.dinhductai.hookferry.ingestion.intake.ReceivedWebhook;
import io.github.dinhductai.hookferry.ingestion.intake.WebhookIntake;
import io.github.dinhductai.hookferry.ingestion.outbox.OutboxRelay.RelayRun;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;

/** The relay from accepted webhook to routed message, against a real PostgreSQL and a real RabbitMQ. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "spring.rabbitmq.channel-rpc-timeout=1s")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class OutboxRelayIntegrationTest {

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

    private static final Instant T0 = Instant.parse("2026-11-29T10:00:00.250Z");
    private static final String QUEUE = "delivery.events";
    private static final String BODY_MARKER = "test-only-body-marker";
    private static final String HEADER_MARKER = "test-only-header-marker";
    private static final String QUERY_MARKER = "test-only-query-marker";

    private static Connection direct;
    private static Channel channel;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private WebhookIntake intake;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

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
    void emptyOutboxAndNoQueue() throws Exception {
        clock.set(T0);
        jdbc.sql("drop trigger if exists test_only_refuse_dispatch on outbox_message")
                .update();
        jdbc.sql("drop trigger if exists test_only_skip_dispatch on outbox_message")
                .update();
        jdbc.sql("truncate outbox_message, intake_event").update();
        if (!direct.isOpen()) {
            direct = TestBroker.directConnection(BROKER);
        }
        if (!channel.isOpen()) {
            channel = direct.createChannel();
        }
        channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);
        channel.queueDelete(QUEUE);
    }

    @Test
    void dispatchesARoutedRecordAndPublishesItsEventExactlyAsReceived() throws Exception {
        bindDurableQueue();
        byte[] body = new byte[1024 * 1024];
        new Random(42).nextBytes(body);
        UUID eventId = accept("test-correlation_1", body, OutboxFixtures.TRACEPARENT);
        UUID messageId = messageIdOf(jdbc, eventId);
        clock.set(T0.plusMillis(5));

        RelayRun run = relay.runOnce();

        assertThat(run).isEqualTo(new RelayRun(1, 0, false));
        Map<String, Object> row = outboxRow(jdbc, messageId);
        assertThat(row)
                .containsEntry("status", "DISPATCHED")
                .containsEntry("publish_attempts", 1)
                .containsEntry("last_error", null);
        assertThat(((Timestamp) row.get("dispatched_at")).toInstant()).isEqualTo(T0.plusMillis(5));
        GetResponse delivered = channel.basicGet(QUEUE, true);
        AMQP.BasicProperties properties = delivered.getProps();
        assertThat(properties.getMessageId()).isEqualTo(messageId.toString());
        assertThat(properties.getType()).isEqualTo("event.accepted");
        assertThat(properties.getContentType()).isEqualTo("application/json");
        assertThat(properties.getDeliveryMode()).isEqualTo(2);
        assertThat(properties.getHeaders().get("x-correlation-id")).hasToString("test-correlation_1");
        assertThat(properties.getHeaders().get("traceparent")).hasToString(OutboxFixtures.TRACEPARENT);
        JsonNode envelope = ContractSchema.parse(delivered.getBody());
        assertThat(ContractSchema.violations(
                        ContractSchema.eventAcceptedResource(EventAcceptedV1.SCHEMA_RESOURCE), envelope))
                .isEmpty();
        assertThat(envelope.get("messageId").stringValue()).isEqualTo(messageId.toString());
        assertThat(envelope.get("occurredAt").stringValue()).isEqualTo("2026-11-29T10:00:00.250Z");
        assertThat(envelope.get("correlationId").stringValue()).isEqualTo("test-correlation_1");
        JsonNode event = envelope.get("event");
        assertThat(event.get("eventId").stringValue()).isEqualTo(eventId.toString());
        assertThat(event.get("receivedAt").stringValue()).isEqualTo("2026-11-29T10:00:00.250Z");
        assertThat(event.get("sourceIp").stringValue()).isEqualTo("203.0.113.7");
        assertThat(event.get("queryString").stringValue()).isEqualTo("q=" + QUERY_MARKER);
        assertThat(event.get("headers").toString())
                .isEqualTo("[[\"Content-Type\",\"application/octet-stream\"],[\"X-Test-Only\",\"" + HEADER_MARKER
                        + "\"],[\"X-Test-Only\",\"second\"]]");
        assertThat(Base64.getDecoder().decode(event.get("bodyBase64").stringValue()))
                .isEqualTo(body);
        assertThat(event.get("bodySize").intValue()).isEqualTo(1024 * 1024);
        assertThat(event.get("bodySha256").stringValue())
                .isEqualTo(HexFormat.of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(body)));
    }

    @Test
    void keepsAReturnedRecordPendingWithBackoffUntilAQueueIsBound() throws Exception {
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_2", bodyWithMarker(), null));

        assertThat(relay.runOnce()).isEqualTo(new RelayRun(0, 1, false));
        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 1)
                .containsEntry("last_error", "RETURNED");
        assertThat(nextAttemptAt(jdbc, messageId)).isEqualTo(T0.plusSeconds(1));

        assertThat(relay.runOnce()).as("not due yet").isEqualTo(new RelayRun(0, 0, false));

        clock.set(T0.plusSeconds(1));
        relay.runOnce();
        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("publish_attempts", 2)
                .containsEntry("last_error", "RETURNED");
        assertThat(nextAttemptAt(jdbc, messageId)).isEqualTo(T0.plusSeconds(3));

        bindDurableQueue();
        clock.set(T0.plusSeconds(3));
        assertThat(relay.runOnce()).isEqualTo(new RelayRun(1, 0, false));
        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("status", "DISPATCHED")
                .containsEntry("publish_attempts", 3)
                .containsEntry("last_error", null);
        assertThat(channel.messageCount(QUEUE)).isEqualTo(1);
    }

    @Test
    void backsOffUpToSixtySecondsAndNeverGivesUp() throws Exception {
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_3", bodyWithMarker(), null));
        List<Long> delays = new ArrayList<>();

        for (int attempt = 1; attempt <= 9; attempt++) {
            Instant now = clock.instant();
            relay.runOnce();
            Instant next = nextAttemptAt(jdbc, messageId);
            delays.add(Duration.between(now, next).toSeconds());
            clock.set(next);
        }

        assertThat(delays).containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L);
        OutboxFixtures.setAttempts(jdbc, messageId, Integer.MAX_VALUE - 1);
        relay.runOnce();
        clock.set(nextAttemptAt(jdbc, messageId));
        relay.runOnce();
        assertThat(outboxRow(jdbc, messageId))
                .as("still tried, the count stopping at its maximum")
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", Integer.MAX_VALUE)
                .containsEntry("last_error", "RETURNED");
        assertThat(Duration.between(clock.instant(), nextAttemptAt(jdbc, messageId)))
                .isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void goesOnAfterANackAndStopsTheRunWhileTheBrokerIsStopped() throws Exception {
        UUID first = messageIdOf(jdbc, accept("test-correlation_4a", bodyWithMarker(), null));
        clock.set(T0.plusMillis(1));
        UUID second = messageIdOf(jdbc, accept("test-correlation_4b", bodyWithMarker(), null));
        clock.set(T0.plusMillis(2));
        UUID third = messageIdOf(jdbc, accept("test-correlation_4c", bodyWithMarker(), null));
        channel.queueDeclare(
                "test-only.refusing", true, false, false, Map.of("x-max-length", 0, "x-overflow", "reject-publish"));
        channel.queueBind("test-only.refusing", Messaging.EVENTS_EXCHANGE, "event.*");

        assertThat(relay.runOnce()).as("a nack is an answer").isEqualTo(new RelayRun(0, 3, false));
        channel.queueDelete("test-only.refusing");
        assertThat(outboxRow(jdbc, third)).containsEntry("last_error", "NACKED");

        clock.set(T0.plusSeconds(2));
        TestBroker.stopBrokerApp(BROKER);
        RelayRun whileStopped;
        try {
            whileStopped = relay.runOnce();
        } finally {
            TestBroker.startBrokerApp(BROKER);
        }

        assertThat(whileStopped).as("one attempt, then the run stops").isEqualTo(new RelayRun(0, 1, false));
        assertThat(outboxRow(jdbc, first))
                .containsEntry("publish_attempts", 2)
                .containsEntry("last_error", "CONNECTION_FAILED");
        assertThat(outboxRow(jdbc, second)).containsEntry("publish_attempts", 1).containsEntry("last_error", "NACKED");
        assertThat(outboxRow(jdbc, third)).containsEntry("publish_attempts", 1);

        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
        bindDurableQueue();
        clock.set(T0.plusSeconds(4));
        assertThat(relay.runOnce()).isEqualTo(new RelayRun(3, 0, false));
        assertThat(channel.messageCount(QUEUE)).isEqualTo(3);
    }

    @Test
    void publishesAgainWhenTheDispatchedUpdateFailsSoTheMessageArrivesAtLeastOnce() throws Exception {
        bindDurableQueue();
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_5", bodyWithMarker(), null));
        jdbc.sql("""
                        create or replace function test_only_refuse_dispatch() returns trigger language plpgsql as $$
                        begin raise exception 'test-only refusal'; end $$""").update();
        jdbc.sql("""
                        create trigger test_only_refuse_dispatch before update on outbox_message for each row
                        when (new.status = 'DISPATCHED') execute function test_only_refuse_dispatch()""").update();

        relay.runOnce();

        assertThat(channel.messageCount(QUEUE)).as("confirmed by the broker").isEqualTo(1);
        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 1);
        assertThat(nextAttemptAt(jdbc, messageId))
                .as("after the backoff, not at once")
                .isEqualTo(T0.plusSeconds(1));

        jdbc.sql("drop trigger test_only_refuse_dispatch on outbox_message").update();
        clock.set(T0.plusSeconds(1));
        relay.runOnce();

        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("status", "DISPATCHED")
                .containsEntry("publish_attempts", 2);
        AMQP.BasicProperties firstCopy = channel.basicGet(QUEUE, true).getProps();
        AMQP.BasicProperties secondCopy = channel.basicGet(QUEUE, true).getProps();
        assertThat(List.of(firstCopy.getMessageId(), secondCopy.getMessageId()))
                .as("the same Broker Message ID twice, for Delivery to deduplicate")
                .containsExactly(messageId.toString(), messageId.toString());
        assertThat(firstCopy
                        .getHeaders()
                        .get("spring_returned_message_correlation")
                        .toString())
                .as("each attempt's own correlation")
                .isNotEqualTo(secondCopy
                        .getHeaders()
                        .get("spring_returned_message_correlation")
                        .toString());
    }

    @Test
    void logsEachRecordWithItsOwnCorrelationIdAndNoWebhookContent(CapturedOutput output) throws Exception {
        bindDurableQueue();
        accept("test-correlation_6a", bodyWithMarker(), null);
        accept("test-correlation_6b", bodyWithMarker(), null);
        MDC.put("correlationId", "test-caller");

        try {
            relay.runOnce();
            assertThat(MDC.get("correlationId"))
                    .as("the caller's value restored")
                    .isEqualTo("test-caller");
        } finally {
            MDC.remove("correlationId");
        }

        List<String> dispatched = output.getOut()
                .lines()
                .filter(line -> line.contains("Outbox record dispatched"))
                .toList();
        assertThat(dispatched).hasSize(2);
        assertThat(dispatched.get(0)).contains("\"correlationId\":\"test-correlation_6a\"", "\"messageId\":");
        assertThat(dispatched.get(1)).contains("\"correlationId\":\"test-correlation_6b\"");
        assertThat(output.getOut()).doesNotContain(BODY_MARKER, HEADER_MARKER, QUERY_MARKER);
    }

    @Test
    void holdsNoDatabaseConnectionTransactionOrLockWhileWaitingForAConfirm() throws Exception {
        bindDurableQueue();
        accept("test-correlation_7-warm-up", bodyWithMarker(), null);
        assertThat(relay.runOnce().dispatched())
                .as("connection and channel open, whatever ran before")
                .isEqualTo(1);
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_7", bodyWithMarker(), null));
        HikariDataSource pool = (HikariDataSource) dataSource;
        CompletableFuture<RelayRun> waiting;

        TestBroker.pause(BROKER);
        try {
            waiting = CompletableFuture.supplyAsync(relay::runOnce);
            await().atMost(Duration.ofSeconds(5)).until(() -> publisher.unconfirmedCount() == 1);

            assertThat(pool.getHikariPoolMXBean().getActiveConnections())
                    .as("connections in use")
                    .isZero();
            assertThat(jdbc.sql("""
                            select count(*) from pg_stat_activity
                            where pid <> pg_backend_pid() and state like 'idle in transaction%'""").query(Long.class).single())
                    .as("open transactions")
                    .isZero();
            assertThat(jdbc.sql("""
                            select count(*) from pg_locks l join pg_class c on c.oid = l.relation
                            where c.relname in ('outbox_message', 'intake_event') and l.pid <> pg_backend_pid()""").query(Long.class).single())
                    .as("locks on the outbox and its events")
                    .isZero();
            assertThat(relay.runOnce()).as("runs never overlap").isEqualTo(RelayRun.SKIPPED);
        } finally {
            TestBroker.unpause(BROKER);
        }

        waiting.get(10, TimeUnit.SECONDS);
        assertThat(outboxRow(jdbc, messageId).get("publish_attempts")).isEqualTo(1);
    }

    @Test
    void backsOffFromTheEndOfAFailedPublishNotFromItsStart() throws Exception {
        bindDurableQueue();
        accept("test-correlation_8-warm-up", bodyWithMarker(), null);
        assertThat(relay.runOnce().dispatched())
                .as("connection and channel open")
                .isEqualTo(1);
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_8", bodyWithMarker(), null));
        RelayRun run;

        TestBroker.pause(BROKER);
        try {
            CompletableFuture<RelayRun> waiting = CompletableFuture.supplyAsync(relay::runOnce);
            await().atMost(Duration.ofSeconds(5)).until(() -> publisher.unconfirmedCount() == 1);
            // The publish outlasts its 1 s backoff: it fails 7 s after the attempt started.
            clock.set(T0.plusSeconds(7));
            run = waiting.get(15, TimeUnit.SECONDS);
        } finally {
            TestBroker.unpause(BROKER);
        }

        assertThat(run).isEqualTo(new RelayRun(0, 1, false));
        assertThat(outboxRow(jdbc, messageId))
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 1)
                .containsEntry("last_error", "TIMEOUT");
        assertThat(nextAttemptAt(jdbc, messageId))
                .as("1 s after the failure, not 1 s after the start")
                .isEqualTo(T0.plusSeconds(8));
    }

    @Test
    void countsNoDispatchWhenTheRecordWasNotMarkedDispatched() throws Exception {
        bindDurableQueue();
        UUID messageId = messageIdOf(jdbc, accept("test-correlation_9", bodyWithMarker(), null));
        // A BEFORE trigger that returns null skips the update, as a record changed by someone else would.
        jdbc.sql("""
                        create or replace function test_only_skip_dispatch() returns trigger language plpgsql as $$
                        begin return null; end $$""").update();
        jdbc.sql("""
                        create trigger test_only_skip_dispatch before update on outbox_message for each row
                        when (new.status = 'DISPATCHED') execute function test_only_skip_dispatch()""").update();

        RelayRun run = relay.runOnce();

        assertThat(channel.messageCount(QUEUE)).as("published and confirmed").isEqualTo(1);
        assertThat(outboxRow(jdbc, messageId)).containsEntry("status", "PENDING");
        assertThat(run).as("no record became DISPATCHED").isEqualTo(new RelayRun(0, 1, false));
    }

    private UUID accept(String correlationId, byte[] body, String traceparent) {
        ReceivedWebhook webhook = new ReceivedWebhook(
                OutboxFixtures.ENDPOINT,
                clock.instant(),
                correlationId,
                "203.0.113.7",
                "q=" + QUERY_MARKER,
                List.of(
                        new ReceivedHeader("Content-Type", "application/octet-stream"),
                        new ReceivedHeader("X-Test-Only", HEADER_MARKER),
                        new ReceivedHeader("X-Test-Only", "second")),
                "application/octet-stream",
                body,
                traceparent);
        return intake.accept(webhook);
    }

    private static byte[] bodyWithMarker() {
        return ("{\"marker\":\"" + BODY_MARKER + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    private static void bindDurableQueue() throws Exception {
        channel.queueDeclare(QUEUE, true, false, false, null);
        channel.queueBind(QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");
    }
}
