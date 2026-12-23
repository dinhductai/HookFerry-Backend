package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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

/** The statements the consumer runs on processed_message, delivery_run and the replica, and their constraints. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class ConsumerRepositoriesIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 11, 30, 10, 0, 0, 0, ZoneOffset.UTC);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private ProcessedMessageRepository processed;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @Autowired
    private EndpointReplicaRepository replica;

    @BeforeEach
    void emptyTables() {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
    }

    @Test
    void recordsAMessageIdOnlyOnceWithItsFirstEvent() {
        UUID messageId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        assertThat(processed.insertIfAbsent(messageId, "event.accepted", eventId, NOW))
                .isTrue();
        assertThat(processed.insertIfAbsent(messageId, "event.accepted", UUID.randomUUID(), NOW.plusSeconds(1)))
                .as("a repeat changes nothing")
                .isFalse();

        assertThat(jdbc.sql("select message_type, event_id, processed_at from processed_message")
                        .query()
                        .listOfRows())
                .singleElement()
                .satisfies(row -> {
                    assertThat(row)
                            .containsEntry("message_type", "event.accepted")
                            .containsEntry("event_id", eventId);
                    assertThat(((Timestamp) row.get("processed_at")).toInstant())
                            .isEqualTo(NOW.toInstant());
                });
        assertThat(processed.findRecordedEventId(messageId)).contains(eventId);
        assertThat(processed.findRecordedEventId(UUID.randomUUID())).isEmpty();
    }

    @Test
    void refusesANewMessageIdWithoutAnEventId() {
        assertThatThrownBy(() -> jdbc.sql("""
                                insert into processed_message (message_id, message_type, processed_at)
                                values (:id, 'event.accepted', now())""").param("id", UUID.randomUUID()).update())
                .as("processed_message_event_id_required")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void createsOneQueuedInitialRunDueAtOnceAndRefusesASecond() {
        AcceptedEvent event = TestEvents.accepted(UUID.randomUUID(), new byte[] {1});
        events.insert(event, NOW);
        UUID runId = UUID.randomUUID();

        runs.insertInitial(runId, event.eventId(), null, NOW);

        Map<String, Object> run = jdbc.sql("""
                        select event_id, endpoint_id, kind, status, destination_url, next_attempt_at = created_at as due_at_once,
                               lease_expires_at, attempt_count, finished_at
                        from delivery_run where run_id = :id""").param("id", runId).query().singleRow();
        assertThat(run)
                .containsEntry("event_id", event.eventId())
                .containsEntry("endpoint_id", event.endpointId())
                .containsEntry("kind", "INITIAL")
                .containsEntry("status", "QUEUED")
                .containsEntry("destination_url", null)
                .containsEntry("due_at_once", true)
                .containsEntry("lease_expires_at", null)
                .containsEntry("attempt_count", 0)
                .containsEntry("finished_at", null);
        assertThatThrownBy(() -> runs.insertInitial(UUID.randomUUID(), event.eventId(), null, NOW))
                .as("one_initial_run_per_event")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> runs.insertInitial(UUID.randomUUID(), UUID.randomUUID(), null, NOW))
                .as("the event must exist")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void refusesAnUnknownRunKindOrStatusAndARepeatedAttemptNumber() {
        AcceptedEvent event = TestEvents.accepted(UUID.randomUUID(), new byte[] {1});
        events.insert(event, NOW);
        UUID runId = UUID.randomUUID();
        runs.insertInitial(runId, event.eventId(), null, NOW);

        assertThatThrownBy(() ->
                        jdbc.sql("update delivery_run set kind = 'REPLAY'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() ->
                        jdbc.sql("update delivery_run set status = 'DONE'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        String attempt = """
                insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at)
                values (:id, :runId, 1, :at)""";
        jdbc.sql(attempt)
                .param("id", UUID.randomUUID())
                .param("runId", runId)
                .param("at", NOW)
                .update();
        assertThatThrownBy(() -> jdbc.sql(attempt)
                        .param("id", UUID.randomUUID())
                        .param("runId", runId)
                        .param("at", NOW)
                        .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void findsTheDestinationOfAReplicatedEndpointWhateverItsStatus() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "DELETED", "http://localhost:8099/test-only-destination");

        assertThat(replica.findDestinationUrl(TestEvents.ENDPOINT))
                .contains("http://localhost:8099/test-only-destination");
        assertThat(replica.findDestinationUrl(UUID.randomUUID())).isEmpty();
    }
}
