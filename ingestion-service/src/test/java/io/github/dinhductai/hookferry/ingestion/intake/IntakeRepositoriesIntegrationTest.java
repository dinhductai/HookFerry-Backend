package io.github.dinhductai.hookferry.ingestion.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.outbox.OutboxMessageRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The V2 tables and their inserts, against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class IntakeRepositoriesIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final Instant RECEIVED = Instant.parse("2026-11-29T10:00:00.123456Z");
    private static final byte[] BODY = {0, 1, (byte) 0xff, 0x7f, 0x0a};

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private IntakeEventRepository events;

    @Autowired
    private OutboxMessageRepository outbox;

    @BeforeEach
    void emptyTables() {
        jdbc.sql("truncate outbox_message, intake_event").update();
    }

    @Test
    void storesTheEventAsReceivedAndItsPendingOutboxRecord() {
        UUID eventId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        ReceivedWebhook webhook = new ReceivedWebhook(
                UUID.randomUUID(),
                RECEIVED,
                "test-correlation_1",
                "0:0:0:0:0:0:0:1",
                "a=1&a=2&b=%20",
                List.of(
                        new ReceivedHeader("X-Test", "first"),
                        new ReceivedHeader("X-Test", "second"),
                        new ReceivedHeader("Content-Type", "application/octet-stream")),
                "application/octet-stream",
                BODY,
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");

        events.insert(eventId, webhook, new byte[32]);
        outbox.insertPendingEventAccepted(
                messageId, eventId, webhook.traceparent(), OffsetDateTime.ofInstant(RECEIVED, ZoneOffset.UTC));

        Map<String, Object> event =
                jdbc.sql("""
                        select endpoint_id, received_at, correlation_id, host(source_ip) as source_ip, query_string,
                               headers::text as headers, content_type, body, body_size, octet_length(body_sha256) as sha_bytes
                        from intake_event where event_id = :eventId""").param("eventId", eventId).query().singleRow();
        assertThat(event)
                .containsEntry("endpoint_id", webhook.endpointId())
                .containsEntry("correlation_id", "test-correlation_1")
                .containsEntry("source_ip", "::1")
                .containsEntry("query_string", "a=1&a=2&b=%20")
                .containsEntry(
                        "headers",
                        "[[\"X-Test\", \"first\"], [\"X-Test\", \"second\"],"
                                + " [\"Content-Type\", \"application/octet-stream\"]]")
                .containsEntry("content_type", "application/octet-stream")
                .containsEntry("body_size", BODY.length)
                .containsEntry("sha_bytes", 32);
        assertThat((byte[]) event.get("body")).isEqualTo(BODY);
        assertThat(((Timestamp) event.get("received_at")).toInstant()).isEqualTo(RECEIVED);
        Map<String, Object> message =
                jdbc.sql("""
                        select event_id, message_type, traceparent, status, publish_attempts, next_attempt_at = created_at
                               as due_at_once, last_error, dispatched_at
                        from outbox_message where message_id = :messageId""").param("messageId", messageId).query().singleRow();
        assertThat(message)
                .containsEntry("event_id", eventId)
                .containsEntry("message_type", "event.accepted")
                .containsEntry("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 0)
                .containsEntry("due_at_once", true)
                .containsEntry("last_error", null)
                .containsEntry("dispatched_at", null);
    }

    @Test
    void refusesAnOutboxRecordWithoutItsEvent() {
        assertThatThrownBy(() -> outbox.insertPendingEventAccepted(
                        UUID.randomUUID(), UUID.randomUUID(), null, OffsetDateTime.now(ZoneOffset.UTC)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void readsTheStoredEventBackExactly() {
        UUID eventId = UUID.randomUUID();
        byte[] hash = new byte[32];
        hash[0] = 1;
        hash[31] = (byte) 0xff;
        ReceivedWebhook webhook = new ReceivedWebhook(
                UUID.randomUUID(),
                RECEIVED,
                "test-correlation_2",
                "203.0.113.7",
                "a=1&a=2",
                List.of(
                        new ReceivedHeader("X-Test", "first"),
                        new ReceivedHeader("X-Test", "second"),
                        new ReceivedHeader("X-Quote", "\"quoted\" \\ value")),
                null,
                BODY,
                null);
        events.insert(eventId, webhook, hash);

        StoredEvent stored = events.findStored(eventId).orElseThrow();

        assertThat(stored.eventId()).isEqualTo(eventId);
        assertThat(stored.endpointId()).isEqualTo(webhook.endpointId());
        assertThat(stored.receivedAt()).isEqualTo(RECEIVED);
        assertThat(stored.sourceAddress()).isEqualTo("203.0.113.7");
        assertThat(stored.queryString()).isEqualTo("a=1&a=2");
        assertThat(stored.headers())
                .containsExactly(
                        List.of("X-Test", "first"),
                        List.of("X-Test", "second"),
                        List.of("X-Quote", "\"quoted\" \\ value"));
        assertThat(stored.contentType()).isNull();
        assertThat(stored.body()).isEqualTo(BODY);
        assertThat(stored.bodySha256()).isEqualTo(hash);
        assertThat(stored.toString()).doesNotContain("quoted", "a=1");
    }

    @Test
    void findsNoStoredEventForAnUnknownId() {
        assertThat(events.findStored(UUID.randomUUID())).isEmpty();
    }
}
