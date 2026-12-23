package io.github.dinhductai.hookferry.delivery.event;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The V2 schema's event table and the run indexes, written and read through the repository. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class EventRepositoryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 11, 30, 10, 0, 0, 0, ZoneOffset.UTC);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private EventRepository events;

    @BeforeEach
    void emptyTables() {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
    }

    @Test
    void storesAnEventExactlyAndReadsItsIdentityBack() {
        byte[] body = new byte[256];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        AcceptedEvent event = TestEvents.accepted(UUID.randomUUID(), body);

        events.insert(event, NOW);

        Map<String, Object> row =
                jdbc.sql("""
                        select body, body_size, host(source_ip) as source_ip, headers::text as headers, stored_at
                        from event where event_id = :id""").param("id", event.eventId()).query().singleRow();
        assertThat((byte[]) row.get("body")).isEqualTo(body);
        assertThat(row)
                .containsEntry("body_size", 256)
                .containsEntry("source_ip", "2001:db8::7")
                .containsEntry(
                        "headers",
                        "[[\"Content-Type\", \"application/octet-stream\"], [\"X-Test-Only\", \"first\"],"
                                + " [\"X-Test-Only\", \"second\"]]");
        assertThat(((Timestamp) row.get("stored_at")).toInstant()).isEqualTo(NOW.toInstant());
        EventIdentity identity = events.findIdentity(event.eventId()).orElseThrow();
        assertThat(identity).isEqualTo(event.identity());
        assertThat(events.findIdentity(UUID.randomUUID())).isEmpty();
    }

    @Test
    void storesAbsentValuesAsNull() {
        AcceptedEvent event = new AcceptedEvent(
                UUID.randomUUID(),
                TestEvents.ENDPOINT,
                Instant.parse("2026-11-30T09:00:00Z"),
                "test-correlation_2",
                null,
                null,
                List.of(),
                null,
                new byte[0],
                TestEvents.sha256(new byte[0]));

        events.insert(event, NOW);

        assertThat(events.findIdentity(event.eventId())).contains(event.identity());
    }

    @Test
    void hasThePlannedIndexes() {
        List<String> indexes = jdbc.sql("""
                        select indexdef from pg_indexes
                        where indexname in ('one_initial_run_per_event', 'waiting_runs_of_endpoint', 'expired_leases')
                        order by indexname""").query(String.class).list();

        assertThat(indexes)
                .containsExactly(
                        "CREATE INDEX expired_leases ON public.delivery_run USING btree (lease_expires_at)"
                                + " WHERE ((status)::text = 'IN_PROGRESS'::text)",
                        "CREATE UNIQUE INDEX one_initial_run_per_event ON public.delivery_run USING btree (event_id)"
                                + " WHERE ((kind)::text = 'INITIAL'::text)",
                        "CREATE INDEX waiting_runs_of_endpoint ON public.delivery_run USING btree (endpoint_id,"
                                + " next_attempt_at) WHERE ((status)::text = 'QUEUED'::text)");
    }
}
