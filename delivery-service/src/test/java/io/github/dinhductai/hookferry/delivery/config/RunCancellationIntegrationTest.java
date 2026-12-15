package io.github.dinhductai.hookferry.delivery.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaWriter.SingleOutcome;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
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

/**
 * M1-5: applying an endpoint change settles its QUEUED runs in the same transaction, against a real PostgreSQL. Runs
 * already IN_PROGRESS or finished, and other endpoints' runs, are never touched.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class RunCancellationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final UUID ENDPOINT = TestEvents.ENDPOINT;
    private static final UUID OTHER = UUID.fromString("5c000000-0000-4000-8000-000000000003");
    private static final UUID PROJECT = UUID.fromString("5b000000-0000-4000-8000-000000000002");
    private static final UUID EPOCH_1 = UUID.fromString("e1000000-0000-4000-8000-000000000001");
    private static final UUID EPOCH_2 = UUID.fromString("e2000000-0000-4000-8000-000000000002");
    private static final String OLD = "http://localhost:8099/test-only-old";
    private static final String NEW = "http://localhost:8099/test-only-new";
    private static final OffsetDateTime CREATED = OffsetDateTime.of(2026, 12, 15, 9, 0, 0, 0, ZoneOffset.UTC);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private EndpointReplicaWriter writer;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @BeforeEach
    void emptyTablesAndBothEndpointsActive() {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, endpoint_replica, config_epoch")
                .update();
        writer.apply(
                EPOCH_1,
                List.of(
                        endpoint(ENDPOINT, 1, EndpointStatus.ACTIVE, OLD),
                        endpoint(OTHER, 1, EndpointStatus.ACTIVE, OLD)));
    }

    @Test
    void disablingCancelsEveryQueuedRunOfTheEndpointOnly() {
        UUID queued = run(ENDPOINT, "QUEUED", OLD);
        UUID unresolved = run(ENDPOINT, "QUEUED", null);
        UUID inProgress = run(ENDPOINT, "IN_PROGRESS", OLD);
        UUID succeeded = run(ENDPOINT, "SUCCEEDED", OLD);
        UUID otherEndpoint = run(OTHER, "QUEUED", OLD);

        assertThat(writer.applyOne(EPOCH_1, endpoint(ENDPOINT, 2, EndpointStatus.DISABLED, OLD)))
                .isEqualTo(SingleOutcome.APPLIED);

        assertThat(state(queued)).isEqualTo("CANCELLED ENDPOINT_DISABLED finished");
        assertThat(state(unresolved)).isEqualTo("CANCELLED ENDPOINT_DISABLED finished");
        assertThat(state(inProgress)).as("keeps its lease").isEqualTo("IN_PROGRESS - open");
        assertThat(state(succeeded)).isEqualTo("SUCCEEDED - open");
        assertThat(state(otherEndpoint)).isEqualTo("QUEUED - open");
    }

    @Test
    void deletingThroughAListCancelsWithItsReason() {
        UUID queued = run(ENDPOINT, "QUEUED", OLD);

        writer.apply(EPOCH_1, List.of(endpoint(ENDPOINT, 2, EndpointStatus.DELETED, OLD)));

        assertThat(state(queued)).isEqualTo("CANCELLED ENDPOINT_DELETED finished");
    }

    @Test
    void aNewDestinationCancelsOnlyQueuedRunsSnapshottedElsewhere() {
        UUID toOld = run(ENDPOINT, "QUEUED", OLD);
        UUID toNew = run(ENDPOINT, "QUEUED", NEW);
        UUID unresolved = run(ENDPOINT, "QUEUED", null);
        UUID inProgress = run(ENDPOINT, "IN_PROGRESS", OLD);

        writer.applyOne(EPOCH_1, endpoint(ENDPOINT, 2, EndpointStatus.ACTIVE, NEW));

        assertThat(state(toOld)).isEqualTo("CANCELLED DESTINATION_CHANGED finished");
        assertThat(state(toNew)).isEqualTo("QUEUED - open");
        assertThat(state(unresolved))
                .as("takes the new destination when claimed")
                .isEqualTo("QUEUED - open");
        assertThat(state(inProgress)).isEqualTo("IN_PROGRESS - open");
    }

    @Test
    void anOlderVersionCancelsNothing() {
        writer.applyOne(EPOCH_1, endpoint(ENDPOINT, 3, EndpointStatus.ACTIVE, OLD));
        UUID queued = run(ENDPOINT, "QUEUED", OLD);

        assertThat(writer.applyOne(EPOCH_1, endpoint(ENDPOINT, 2, EndpointStatus.DISABLED, OLD)))
                .isEqualTo(SingleOutcome.UNCHANGED);

        assertThat(state(queued)).isEqualTo("QUEUED - open");
    }

    @Test
    void anEndpointGoneFromANewEpochHasItsRunsCancelled() {
        UUID gone = run(OTHER, "QUEUED", OLD);
        UUID kept = run(ENDPOINT, "QUEUED", OLD);

        writer.apply(EPOCH_2, List.of(endpoint(ENDPOINT, 1, EndpointStatus.ACTIVE, OLD)));

        assertThat(state(gone)).isEqualTo("CANCELLED ENDPOINT_DELETED finished");
        assertThat(state(kept)).isEqualTo("QUEUED - open");
    }

    @Test
    void aViewFromAnotherEpochChangesNothing() {
        UUID queued = run(ENDPOINT, "QUEUED", OLD);

        assertThat(writer.applyOne(EPOCH_2, endpoint(ENDPOINT, 9, EndpointStatus.DISABLED, OLD)))
                .isEqualTo(SingleOutcome.OTHER_EPOCH);

        assertThat(state(queued)).isEqualTo("QUEUED - open");
    }

    private UUID run(UUID endpointId, String status, @Nullable String destination) {
        UUID eventId = UUID.randomUUID();
        events.insert(TestEvents.accepted(eventId, new byte[] {1}), CREATED);
        jdbc.sql("update event set endpoint_id = :endpointId where event_id = :eventId")
                .param("endpointId", endpointId)
                .param("eventId", eventId)
                .update();
        UUID runId = UUID.randomUUID();
        runs.insertInitial(runId, eventId, destination, CREATED);
        if (!status.equals("QUEUED")) {
            jdbc.sql("""
                            update delivery_run set status = :status, attempt_count = 1,
                                lease_expires_at = case when :status = 'IN_PROGRESS' then :at end,
                                finished_at = case when :status = 'IN_PROGRESS' then null else :at end
                            where run_id = :runId""")
                    .param("status", status)
                    .param("at", CREATED.plusMinutes(1))
                    .param("runId", runId)
                    .update();
        }
        return runId;
    }

    /** Status, reason, and "finished" for a cancelled run with its finish time set; "open" otherwise. */
    private String state(UUID runId) {
        return jdbc.sql("""
                        select status || ' ' || coalesce(cancel_reason, '-') || ' '
                               || case when status = 'CANCELLED' and finished_at is not null then 'finished'
                                       else 'open' end
                        from delivery_run where run_id = :runId""").param("runId", runId).query(String.class).single();
    }

    private static ReplicatedEndpoint endpoint(
            UUID endpointId, long configVersion, EndpointStatus status, String destinationUrl) {
        return new ReplicatedEndpoint(endpointId, PROJECT, "test-only endpoint", configVersion, status, destinationUrl);
    }
}
