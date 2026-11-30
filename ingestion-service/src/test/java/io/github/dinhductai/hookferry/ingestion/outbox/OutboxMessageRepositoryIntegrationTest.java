package io.github.dinhductai.hookferry.ingestion.outbox;

import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.outboxRow;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.utc;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.intake.IntakeEventRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class OutboxMessageRepositoryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final Instant NOW = Instant.parse("2026-11-29T10:00:00.123456Z");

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
    void findsDueRecordsEarliestDueFirstWithTheirCorrelationId() {
        UUID later = pending(NOW.minusSeconds(1), "correlation-later", null);
        UUID earlier = pending(NOW.minusSeconds(5), "correlation-earlier", OutboxFixtures.TRACEPARENT);
        UUID dueExactlyNow = pending(NOW, "correlation-now", null);

        List<DueOutboxRecord> due = outbox.findDue(utc(NOW), 50);

        assertThat(due).extracting(DueOutboxRecord::messageId).containsExactly(earlier, later, dueExactlyNow);
        DueOutboxRecord first = due.getFirst();
        assertThat(first.correlationId()).isEqualTo("correlation-earlier");
        assertThat(first.traceparent()).isEqualTo(OutboxFixtures.TRACEPARENT);
        assertThat(first.createdAt()).isEqualTo(NOW.minusSeconds(5));
        assertThat(first.publishAttempts()).isZero();
        assertThat(due.get(1).traceparent()).isNull();
    }

    @Test
    void skipsRecordsNotYetDueDispatchedOrOfAnotherType() {
        pending(NOW.plusMillis(1), "correlation-future", null);
        UUID dispatched = pending(NOW.minusSeconds(1), "correlation-dispatched", null);
        jdbc.sql("update outbox_message set status = 'DISPATCHED' where message_id = :id")
                .param("id", dispatched)
                .update();
        UUID otherType = pending(NOW.minusSeconds(1), "correlation-other", null);
        jdbc.sql("update outbox_message set message_type = 'event.redelivered' where message_id = :id")
                .param("id", otherType)
                .update();

        assertThat(outbox.findDue(utc(NOW), 50)).isEmpty();
    }

    @Test
    void returnsAtMostTheBatchSize() {
        for (int i = 0; i < 5; i++) {
            pending(NOW.minusSeconds(10 - i), "correlation-" + i, null);
        }

        assertThat(outbox.findDue(utc(NOW), 3)).hasSize(3);
    }

    @Test
    void startsAnAttemptOnlyFromTheAttemptCountItSaw() {
        UUID messageId = pending(NOW, "correlation-start", null);
        Instant next = NOW.plusSeconds(1);

        assertThat(outbox.startAttempt(messageId, 1, 2, utc(next)))
                .as("stale count")
                .isFalse();
        assertThat(outbox.startAttempt(messageId, 0, 1, utc(next))).isTrue();

        Map<String, Object> row = outboxRow(jdbc, messageId);
        assertThat(row).containsEntry("status", "PENDING").containsEntry("publish_attempts", 1);
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isEqualTo(next);
        assertThat(outbox.startAttempt(messageId, 0, 1, utc(next)))
                .as("already started")
                .isFalse();
    }

    @Test
    void marksDispatchedAndClearsTheLastErrorOnlyAtTheSameAttempt() {
        UUID messageId = pending(NOW, "correlation-dispatch", null);
        outbox.startAttempt(messageId, 0, 1, utc(NOW.plusSeconds(1)));
        outbox.recordFailure(messageId, 1, PublishFailure.RETURNED, utc(NOW.plusSeconds(1)));
        outbox.startAttempt(messageId, 1, 2, utc(NOW.plusSeconds(2)));

        assertThat(outbox.markDispatched(messageId, 1, utc(NOW)))
                .as("an earlier attempt")
                .isFalse();
        assertThat(outbox.markDispatched(messageId, 2, utc(NOW.plusSeconds(3)))).isTrue();

        Map<String, Object> row = outboxRow(jdbc, messageId);
        assertThat(row)
                .containsEntry("status", "DISPATCHED")
                .containsEntry("publish_attempts", 2)
                .containsEntry("last_error", null);
        assertThat(((Timestamp) row.get("dispatched_at")).toInstant()).isEqualTo(NOW.plusSeconds(3));
        assertThat(outbox.markDispatched(messageId, 2, utc(NOW)))
                .as("already dispatched")
                .isFalse();
        assertThat(outbox.recordFailure(messageId, 2, PublishFailure.TIMEOUT, utc(NOW.plusSeconds(9))))
                .as("a late failure")
                .isFalse();
        assertThat(outboxRow(jdbc, messageId)).containsEntry("last_error", null);
    }

    @Test
    void recordsAFailureWithItsNextAttemptAndKeepsTheRecordPending() {
        UUID messageId = pending(NOW, "correlation-failure", null);
        outbox.startAttempt(messageId, 0, 1, utc(NOW.plusSeconds(1)));

        assertThat(outbox.recordFailure(messageId, 1, PublishFailure.NACKED, utc(NOW.plusSeconds(6))))
                .isTrue();

        Map<String, Object> row = outboxRow(jdbc, messageId);
        assertThat(row)
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 1)
                .containsEntry("last_error", "NACKED")
                .containsEntry("dispatched_at", null);
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isEqualTo(NOW.plusSeconds(6));
        assertThat(outbox.recordFailure(messageId, 2, PublishFailure.TIMEOUT, utc(NOW)))
                .as("another attempt's failure")
                .isFalse();
    }

    private UUID pending(Instant createdAt, String correlationId, String traceparent) {
        UUID eventId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        events.insert(
                eventId, OutboxFixtures.webhook(createdAt, correlationId, new byte[] {1}, traceparent), new byte[32]);
        outbox.insertPendingEventAccepted(messageId, eventId, traceparent, utc(createdAt));
        return messageId;
    }
}
