package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestSecrets;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredAttempt;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredEvent;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredRun;
import io.github.dinhductai.hookferry.delivery.query.EventQueryStore.EventSnapshot;
import io.github.dinhductai.hookferry.delivery.secrets.V7__encrypt_destinations;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The query API's SQL against a real PostgreSQL, with every statement counted. The repository runs here without
 * Spring's transactions; {@code EventSnapshotIntegrationTest} covers those.
 *
 * <p>This database is the test's own: it allows several runs per event, which V2 does not yet, to check the order of
 * runs that M2's replays will create.
 */
@Testcontainers
class EventQueryRepositoryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final UUID ENDPOINT = UUID.fromString("e0000000-0000-4000-8000-000000000001");
    private static final UUID NO_REPLICA = UUID.fromString("e0000000-0000-4000-8000-000000000002");

    private static SingleConnectionDataSource arranging;
    private static SingleConnectionDataSource reading;
    private static QueryRows rows;
    private static JdbcClient jdbc;
    private static CountingDataSource counting;
    private static EventQueryRepository repository;
    private static EventQueryStore store;

    @BeforeAll
    static void migrateAndAllowSeveralRuns() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .javaMigrations(new V7__encrypt_destinations(TestSecrets.BOX))
                .load()
                .migrate();
        arranging = TestDatabase.singleConnection(POSTGRES);
        reading = TestDatabase.singleConnection(POSTGRES);
        jdbc = JdbcClient.create(arranging);
        rows = new QueryRows(jdbc);
        rows.allowSeveralRunsPerEvent();
        counting = new CountingDataSource(reading);
        repository = new EventQueryRepository(
                JdbcClient.create(counting), JsonMapper.builder().build());
        store = new EventQueryStore(repository);
    }

    @AfterAll
    static void closeConnections() {
        arranging.destroy();
        reading.destroy();
    }

    @BeforeEach
    void emptyTables() {
        rows.emptyTables();
        rows.endpoint(ENDPOINT, "test-only endpoint");
        counting.takeStatements();
    }

    @Test
    void listsNothingWhenNoEventIsStored() {
        assertThat(repository.findLatest(50)).isEmpty();
        assertThat(counting.takeStatements()).hasSize(1);
    }

    @Test
    void listsNewestFirstWithTheEventIdBreakingATieAsPostgresqlOrdersIt() {
        List<UUID> sameTime = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            UUID eventId = UUID.randomUUID();
            sameTime.add(eventId);
            rows.event(eventId, ENDPOINT, T0);
        }
        UUID newer = UUID.randomUUID();
        rows.event(newer, ENDPOINT, T0.plusMillis(1));
        UUID older = UUID.randomUUID();
        rows.event(older, ENDPOINT, T0.minusSeconds(60));

        List<UUID> listed =
                repository.findLatest(50).stream().map(EventSummary::eventId).toList();

        // PostgreSQL orders UUIDs by their bytes, which is the order of their lower-case text, not UUID.compareTo.
        List<UUID> tied = sameTime.stream()
                .sorted(Comparator.comparing(UUID::toString).reversed())
                .toList();
        List<UUID> expected = new ArrayList<>();
        expected.add(newer);
        expected.addAll(tied);
        expected.add(older);
        assertThat(listed).containsExactlyElementsOf(expected);
    }

    @Test
    void returnsOnlyTheNewestEventsUpToTheLimit() {
        for (int i = 0; i < 5; i++) {
            rows.event(UUID.randomUUID(), ENDPOINT, T0.plusSeconds(i));
        }

        assertThat(repository.findLatest(3))
                .extracting(EventSummary::receivedAt)
                .containsExactly(T0.plusSeconds(4), T0.plusSeconds(3), T0.plusSeconds(2));
        assertThat(repository.findLatest(1)).hasSize(1);
        assertThat(repository.findLatest(200)).hasSize(5);
    }

    @Test
    void picksTheRunCreatedLastAndItsAttemptWithTheHighestNumberEvenInFlight() {
        UUID eventId = UUID.randomUUID();
        rows.event(eventId, ENDPOINT, T0);
        UUID first = UUID.randomUUID();
        rows.run(first, eventId, "INITIAL", "FAILED", 1, T0);
        rows.attempt(first, 1, T0, "HTTP_ERROR", 500, "[]", new byte[0], null);
        // Two replays created at the same time: the run ID breaks the tie.
        UUID replayA = UUID.fromString("a0000000-0000-4000-8000-00000000000a");
        UUID replayB = UUID.fromString("b0000000-0000-4000-8000-00000000000b");
        rows.run(replayA, eventId, "REPLAY", "QUEUED", 0, T0.plusSeconds(5));
        rows.run(replayB, eventId, "REPLAY", "IN_PROGRESS", 2, T0.plusSeconds(5));
        rows.attempt(replayB, 1, T0.plusSeconds(6), "INTERRUPTED", null, null, null, "LEASE_EXPIRED");
        rows.attemptInFlight(replayB, 2, T0.plusSeconds(70));

        EventSummary summary = repository.findLatest(50).getFirst();

        assertThat(summary.latestRun())
                .isEqualTo(new LatestRun(
                        replayB,
                        "REPLAY",
                        "IN_PROGRESS",
                        null,
                        2,
                        null,
                        new LastAttempt(2, T0.plusSeconds(70), null, null, null, null)));
    }

    @Test
    void keepsNullsForAnUnknownEndpointARunWithoutAttemptsAndAnEventWithoutRuns() {
        UUID ofUnknownEndpoint = UUID.randomUUID();
        rows.event(ofUnknownEndpoint, NO_REPLICA, T0.plusSeconds(2));
        rows.run(UUID.randomUUID(), ofUnknownEndpoint, "INITIAL", "QUEUED", 0, T0.plusSeconds(2));
        UUID withoutRun = UUID.randomUUID();
        rows.event(withoutRun, ENDPOINT, T0.plusSeconds(1));
        rows.event(UUID.randomUUID(), ENDPOINT, T0, "[[\"X-Test-Only\", \"no content type\"]]", null, new byte[0]);

        List<EventSummary> listed = repository.findLatest(50);

        assertThat(listed.get(0).endpointName()).isNull();
        assertThat(listed.get(0).latestRun()).isNotNull();
        assertThat(listed.get(0).latestRun().lastAttempt()).isNull();
        assertThat(listed.get(1).endpointName()).isEqualTo("test-only endpoint");
        assertThat(listed.get(1).latestRun()).isNull();
        assertThat(listed.get(2).contentType()).isNull();
        assertThat(listed.get(2).bodySize()).isZero();
    }

    @Test
    void reportsEveryRunStateAsStored() {
        record Case(String status, int attempts, String lastOutcome, Integer lastStatus) {}
        List<Case> cases = List.of(
                new Case("QUEUED", 0, null, null),
                new Case("IN_PROGRESS", 1, null, null),
                new Case("SUCCEEDED", 1, "SUCCEEDED", 200),
                new Case("FAILED", 1, "HTTP_ERROR", 404),
                new Case("EXHAUSTED", 1, "HTTP_ERROR", 503),
                // Interrupted, then queued again by lease recovery.
                new Case("QUEUED", 1, "INTERRUPTED", null));
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            UUID eventId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            rows.event(eventId, ENDPOINT, T0.minusSeconds(i));
            rows.run(runId, eventId, "INITIAL", c.status(), c.attempts(), T0.minusSeconds(i));
            if (c.attempts() == 1 && c.lastOutcome() == null) {
                rows.attemptInFlight(runId, 1, T0);
            } else if (c.attempts() == 1) {
                rows.attempt(runId, 1, T0, c.lastOutcome(), c.lastStatus(), null, null, null);
            }
        }

        List<EventSummary> listed = repository.findLatest(50);

        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            LatestRun run = listed.get(i).latestRun();
            assertThat(run.status()).isEqualTo(c.status());
            assertThat(run.attemptCount()).isEqualTo(c.attempts());
            assertThat(run.nextAttemptAt())
                    .as("only a queued run has one")
                    .isEqualTo(c.status().equals("QUEUED") ? T0.minusSeconds(i) : null);
            if (c.attempts() == 0) {
                assertThat(run.lastAttempt()).isNull();
            } else {
                assertThat(run.lastAttempt().outcome()).isEqualTo(c.lastOutcome());
                assertThat(run.lastAttempt().statusCode()).isEqualTo(c.lastStatus());
                assertThat(run.lastAttempt().durationMillis()).isEqualTo(c.lastOutcome() == null ? null : 25);
                assertThat(run.lastAttempt().finishedAt() == null).isEqualTo(c.lastOutcome() == null);
            }
        }
    }

    @Test
    void readsAnEventWithItsRunsNewestFirstAndEveryAttemptAsStored() {
        UUID eventId = UUID.randomUUID();
        byte[] body = {0, 1, 2, (byte) 0xFF};
        rows.event(
                eventId,
                ENDPOINT,
                T0,
                "[[\"Content-Type\", \"application/octet-stream\"], [\"X-Test-Only\", \"a\"], [\"x-test-only\", \"b\"]]",
                "",
                body);
        UUID older = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        rows.run(older, eventId, "INITIAL", "SUCCEEDED", 2, T0);
        rows.run(newer, eventId, "REPLAY", "IN_PROGRESS", 1, T0.plusSeconds(30));
        rows.attempt(
                older, 2, T0.plusSeconds(70), "SUCCEEDED", 204, "[[\"content-length\", \"0\"]]", new byte[0], null);
        rows.attempt(older, 1, T0, "INTERRUPTED", null, null, null, "LEASE_EXPIRED");
        rows.attemptInFlight(newer, 1, T0.plusSeconds(31));

        EventSnapshot snapshot = store.snapshot(eventId).orElseThrow();

        assertThat(counting.takeStatements()).as("event, runs, attempts").hasSize(3);
        StoredEvent event = snapshot.event();
        assertThat(event.endpointName()).isEqualTo("test-only endpoint");
        assertThat(event.receivedAt()).isEqualTo(T0);
        assertThat(event.correlationId()).isEqualTo("test-correlation_query");
        assertThat(event.sourceIp()).isEqualTo("2001:db8::7");
        assertThat(event.queryString()).as("an empty query string stays empty").isEmpty();
        assertThat(event.headers())
                .containsExactly(
                        List.of("Content-Type", "application/octet-stream"),
                        List.of("X-Test-Only", "a"),
                        List.of("x-test-only", "b"));
        assertThat(event.contentType()).isEqualTo("application/octet-stream");
        assertThat(event.body()).isEqualTo(body);
        assertThat(event.bodySize()).isEqualTo(4);
        assertThat(event.bodySha256()).isEqualTo(HexFormat.of().formatHex(QueryRows.sha256(body)));
        assertThat(snapshot.runs()).extracting(StoredRun::runId).containsExactly(newer, older);
        assertThat(snapshot.runs().get(1).finishedAt()).isEqualTo(T0);
        assertThat(snapshot.runs().getFirst().finishedAt()).isNull();

        List<StoredAttempt> ofOlder = snapshot.attempts().stream()
                .filter(attempt -> attempt.runId().equals(older))
                .toList();
        assertThat(ofOlder).extracting(StoredAttempt::attemptNumber).containsExactly(1, 2);
        StoredAttempt interrupted = ofOlder.get(0);
        assertThat(interrupted.responseHeaders()).as("no response").isNull();
        assertThat(interrupted.responseExcerpt()).as("no response").isNull();
        assertThat(interrupted.errorDetail()).isEqualTo("LEASE_EXPIRED");
        StoredAttempt succeeded = ofOlder.get(1);
        assertThat(succeeded.responseHeaders()).containsExactly(List.of("content-length", "0"));
        assertThat(succeeded.responseExcerpt()).as("an empty response body").isEmpty();
        assertThat(succeeded.durationMillis()).isEqualTo(25);
        StoredAttempt inFlight = snapshot.attempts().stream()
                .filter(attempt -> attempt.runId().equals(newer))
                .findFirst()
                .orElseThrow();
        assertThat(inFlight.finishedAt()).isNull();
        assertThat(inFlight.outcome()).isNull();
        assertThat(inFlight.statusCode()).isNull();
        assertThat(inFlight.durationMillis()).isNull();
    }

    @Test
    void readsAnUnknownEventInOneStatement() {
        assertThat(store.snapshot(UUID.randomUUID())).isEmpty();
        assertThat(counting.takeStatements()).hasSize(1);
    }

    @Test
    void takesOneStatementForTheListAndThreeForADetailHoweverManyRunsAndAttempts() {
        UUID busy = UUID.randomUUID();
        for (int i = 0; i < 120; i++) {
            UUID eventId = i == 0 ? busy : UUID.randomUUID();
            rows.event(eventId, ENDPOINT, T0.minusSeconds(i));
            for (int r = 0; r < 3; r++) {
                UUID runId = UUID.randomUUID();
                rows.run(runId, eventId, r == 0 ? "INITIAL" : "REPLAY", "FAILED", 3, T0.plusSeconds(r));
                for (int a = 1; a <= 3; a++) {
                    rows.attempt(runId, a, T0.plusSeconds(a), "TIMEOUT", null, null, null, "RESPONSE_TIMEOUT");
                }
            }
        }
        counting.takeStatements();

        assertThat(repository.findLatest(200)).hasSize(120);
        List<String> list = counting.takeStatements();
        EventSnapshot snapshot = store.snapshot(busy).orElseThrow();
        List<String> detail = counting.takeStatements();

        assertThat(list).hasSize(1);
        assertThat(detail).hasSize(3);
        assertThat(snapshot.runs()).hasSize(3);
        assertThat(snapshot.attempts()).hasSize(9);
        // The list reads no body, headers, query string, response or destination; nothing reads a destination.
        assertThat(list.getFirst())
                .doesNotContainPattern("\\bbody\\b")
                .doesNotContain("headers")
                .doesNotContain("query_string")
                .doesNotContain("response_")
                .doesNotContain("destination_url");
        assertThat(detail).noneMatch(sql -> sql.contains("destination_url"));
    }

    /**
     * With representative data, PostgreSQL serves the list and the detail's runs from the V4 indexes, and the latest
     * attempt from the unique key on (run_id, attempt_number), rather than scanning and sorting the tables.
     */
    @Test
    void servesTheQueriesFromTheirIndexesOnRepresentativeData() {
        jdbc.sql("""
                        insert into event (event_id, endpoint_id, received_at, correlation_id, headers, body, body_size,
                                           body_sha256)
                        select gen_random_uuid(), :endpointId, now() - make_interval(secs => i), 'test-correlation_plan',
                               '[]', '\\x7b7d', 2, sha256('\\x7b7d')
                        from generate_series(1, 20000) i""").param("endpointId", ENDPOINT).update();
        jdbc.sql("""
                        insert into delivery_run (run_id, event_id, endpoint_id, kind, status, next_attempt_at, attempt_count,
                                                  created_at, finished_at)
                        select gen_random_uuid(), event_id, endpoint_id, kind, 'SUCCEEDED', received_at, 1,
                               received_at + make_interval(secs => n), received_at + make_interval(secs => n)
                        from event, (values (0, 'INITIAL'), (1, 'REPLAY')) runs (n, kind)""").update();
        jdbc.sql("""
                        insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at, finished_at,
                                                      outcome, status_code, duration_ms)
                        select gen_random_uuid(), run_id, 1, created_at, created_at, 'SUCCEEDED', 200, 5
                        from delivery_run""").update();
        jdbc.sql("analyze event, delivery_run, delivery_attempt, endpoint_replica")
                .update();
        UUID someEvent = jdbc.sql("select event_id from event order by received_at limit 1")
                .query(UUID.class)
                .single();

        String list = explain(EventQueryRepository.LATEST_EVENTS.replace(":limit", "50"));
        String older = explain(EventQueryRepository.EVENTS_BEFORE
                .replace(":receivedAt", "now() - interval '2 hours'")
                .replace(":eventId", "'" + someEvent + "'::uuid")
                .replace(":limit", "50"));
        String runs = explain(EventQueryRepository.RUNS.replace(":eventId", "'" + someEvent + "'"));
        String event = explain(EventQueryRepository.EVENT.replace(":eventId", "'" + someEvent + "'"));
        String attempts = explain(EventQueryRepository.ATTEMPTS.replace(":eventId", "'" + someEvent + "'"));

        assertThat(list)
                .satisfies(plan -> assertUsesIndex(plan, "event_newest_first"))
                .satisfies(plan -> assertUsesIndex(plan, "runs_of_event_newest_first"))
                .satisfies(plan -> assertUsesIndex(plan, "delivery_attempt_run_id_attempt_number_key"))
                .doesNotContain("Seq Scan on event")
                .doesNotContain("Seq Scan on delivery_run");
        assertThat(older)
                .satisfies(plan -> assertUsesIndex(plan, "event_newest_first"))
                .doesNotContain("Seq Scan on event")
                .doesNotContain("Seq Scan on delivery_run");
        assertThat(runs)
                .satisfies(plan -> assertUsesIndex(plan, "runs_of_event_newest_first"))
                .doesNotContain("Seq Scan");
        assertThat(event).satisfies(plan -> assertUsesIndex(plan, "event_pkey")).doesNotContain("Seq Scan on event");
        assertThat(attempts)
                .satisfies(plan -> assertUsesIndex(plan, "runs_of_event_newest_first"))
                .satisfies(plan -> assertUsesIndex(plan, "delivery_attempt_run_id_attempt_number_key"))
                .doesNotContain("Seq Scan");
    }

    /** An index scan, an index-only scan or a bitmap index scan of the index, in either direction. */
    private static void assertUsesIndex(String plan, String index) {
        assertThat(plan)
                .as(plan)
                .containsPattern("(Index Scan|Index Only Scan)( Backward)? using " + index + " |Bitmap Index Scan on "
                        + index + " ");
    }

    private static String explain(String sql) {
        return String.join("\n", jdbc.sql("explain " + sql).query(String.class).list());
    }

    @Test
    void keepsTheBodyBytesExactly() {
        UUID eventId = UUID.randomUUID();
        byte[] body = "test-only-body-marker café \u0000 €".getBytes(StandardCharsets.UTF_8);
        rows.event(eventId, ENDPOINT, T0, "[]", null, body);

        StoredEvent event = store.snapshot(eventId).orElseThrow().event();

        assertThat(event.body()).isEqualTo(body);
        assertThat(event.queryString()).as("no query string").isNull();
        assertThat(event.headers()).isEmpty();
        // Not "caf": the random event ID in toString() can hold those three hex digits.
        assertThat(event.toString()).doesNotContain("test-only-body-marker");
    }
}
