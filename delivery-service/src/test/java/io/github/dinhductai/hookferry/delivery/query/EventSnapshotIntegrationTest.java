package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredAttempt;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredRun;
import io.github.dinhductai.hookferry.delivery.query.EventQueryStore.EventSnapshot;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * The detail's three statements through Spring's transactional proxy, while another transaction records the run and
 * its attempt between the second and the third. The repository pauses there, on latches, so the order is certain.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class EventSnapshotIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final JdbcClient jdbc = JdbcClient.create(connection);
    private final QueryRows rows = new QueryRows(jdbc);
    private final ExecutorService reader = Executors.newSingleThreadExecutor();

    @Autowired
    private EventQueryStore store;

    /** The primary bean: the pausing repository, perhaps behind Spring's proxy. */
    @Autowired
    private EventQueryRepository repository;

    @Autowired
    private Probe probe;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private HikariDataSource pool;

    private UUID eventId;
    private UUID runId;

    @BeforeEach
    void anEventWhoseAttemptIsInFlight() {
        rows.emptyTables();
        eventId = UUID.randomUUID();
        runId = UUID.randomUUID();
        rows.event(eventId, UUID.randomUUID(), T0);
        rows.run(runId, eventId, "INITIAL", "IN_PROGRESS", 1, T0);
        rows.attemptInFlight(runId, 1, T0);
    }

    @AfterEach
    void stopReadingAndCloseTheTestConnection() {
        probe.pause = null;
        reader.shutdownNow();
        connection.destroy();
    }

    @Test
    void readsOneSnapshotWhileTheRunIsRecordedBetweenItsStatements() throws Exception {
        EventSnapshot snapshot =
                readWhileRecording(() -> store.snapshot(eventId).orElseThrow());

        StoredRun run = snapshot.runs().getFirst();
        StoredAttempt attempt = snapshot.attempts().getFirst();
        assertThat(run.status()).isEqualTo("IN_PROGRESS");
        assertThat(attempt.outcome())
                .as("the attempt as it was when the run was read")
                .isNull();
        assertThat(attempt.finishedAt()).isNull();
        assertThat(attempt.statusCode()).isNull();
        // Read again, the recorded state shows in both.
        EventSnapshot later = store.snapshot(eventId).orElseThrow();
        assertThat(later.runs().getFirst().status()).isEqualTo("SUCCEEDED");
        assertThat(later.attempts().getFirst().outcome()).isEqualTo("SUCCEEDED");
    }

    /** The control: the same three statements in PostgreSQL's default isolation mix the two states. */
    @Test
    void wouldShowAFinishedAttemptUnderARunStillInProgressAtReadCommitted() throws Exception {
        TransactionTemplate readCommitted = new TransactionTemplate(transactions);
        readCommitted.setReadOnly(true);
        readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        EventSnapshot mixed = readWhileRecording(() -> readCommitted.execute(status -> new EventSnapshot(
                repository.findEvent(eventId).orElseThrow(),
                repository.findRuns(eventId),
                repository.findAttempts(eventId))));

        assertThat(mixed.runs().getFirst().status()).isEqualTo("IN_PROGRESS");
        assertThat(mixed.attempts().getFirst().outcome()).isEqualTo("SUCCEEDED");
        assertThat(probe.isolationSeen).isEqualTo("read committed");
    }

    @Test
    void runsReadOnlyAtRepeatableReadThroughTheTransactionalProxy() {
        assertThat(AopUtils.isAopProxy(store)).isTrue();

        store.snapshot(eventId).orElseThrow();

        assertThat(probe.isolationSeen).as("PostgreSQL's transaction_isolation").isEqualTo("repeatable read");
        assertThat(probe.readOnlySeen).as("PostgreSQL's transaction_read_only").isEqualTo("on");
        assertThat(probe.springReadOnly).isTrue();
        assertThat(probe.springIsolation).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
    }

    @Test
    void returnsDetachedDataWithTheConnectionAlreadyReleased() {
        EventSnapshot snapshot = store.snapshot(eventId).orElseThrow();

        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                .isFalse();
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(snapshot.event().body()).isEqualTo("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(snapshot.attempts()).hasSize(1);
    }

    @Test
    void runsTheListReadOnlyThroughTheProxyToo() {
        assertThat(store.latest(50)).hasSize(1);

        assertThat(probe.listReadOnly).isTrue();
    }

    /**
     * Reads on another thread, which pauses after reading the runs; meanwhile this thread records the attempt and the
     * run in one transaction, as the dispatcher does, and lets the read go on.
     */
    private EventSnapshot readWhileRecording(Supplier<EventSnapshot> read) throws Exception {
        CountDownLatch runsRead = new CountDownLatch(1);
        CountDownLatch recorded = new CountDownLatch(1);
        probe.pause = new Pause(runsRead, recorded);
        Future<EventSnapshot> reading = reader.submit(read::get);
        assertThat(runsRead.await(10, TimeUnit.SECONDS))
                .as("the read reached the pause")
                .isTrue();

        jdbc.sql("""
                        with attempt as (
                            update delivery_attempt
                            set finished_at = started_at + interval '5 milliseconds', outcome = 'SUCCEEDED',
                                status_code = 200, duration_ms = 5
                            where run_id = :runId and attempt_number = 1)
                        update delivery_run set status = 'SUCCEEDED', finished_at = now(), lease_expires_at = null
                        where run_id = :runId""").param("runId", runId).update();
        recorded.countDown();

        EventSnapshot snapshot = reading.get(10, TimeUnit.SECONDS);
        probe.pause = null;
        return snapshot;
    }

    record Pause(CountDownLatch runsRead, CountDownLatch recorded) {}

    /** What the repository saw inside its transaction, and where it should pause: shared with the test. */
    static final class Probe {

        volatile @Nullable Pause pause;
        volatile @Nullable String isolationSeen;
        volatile @Nullable String readOnlySeen;
        volatile boolean springReadOnly;
        volatile @Nullable Integer springIsolation;
        volatile boolean listReadOnly;
    }

    /** The real repository, which also notes what its transaction looks like and can pause after reading the runs. */
    static class PausingRepository extends EventQueryRepository {

        private final JdbcClient jdbc;
        private final Probe probe;

        PausingRepository(JdbcClient jdbc, JsonMapper json, Probe probe) {
            super(jdbc, json);
            this.jdbc = jdbc;
            this.probe = probe;
        }

        @Override
        List<EventSummary> findLatest(int limit) {
            probe.listReadOnly = TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    && "on".equals(setting("transaction_read_only"));
            return super.findLatest(limit);
        }

        @Override
        List<StoredRun> findRuns(UUID eventId) {
            List<StoredRun> runs = super.findRuns(eventId);
            probe.isolationSeen = setting("transaction_isolation");
            probe.readOnlySeen = setting("transaction_read_only");
            probe.springReadOnly = TransactionSynchronizationManager.isCurrentTransactionReadOnly();
            probe.springIsolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
            Pause paused = probe.pause;
            if (paused != null) {
                paused.runsRead().countDown();
                try {
                    if (!paused.recorded().await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("The test never recorded the run");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
            return runs;
        }

        private String setting(String name) {
            return jdbc.sql("select current_setting(:name)")
                    .param("name", name)
                    .query(String.class)
                    .single();
        }
    }

    @TestConfiguration
    static class PausingRepositoryConfiguration {

        @Bean
        Probe probe() {
            return new Probe();
        }

        @Bean
        @Primary
        PausingRepository pausingRepository(JdbcClient jdbc, JsonMapper json, Probe probe) {
            return new PausingRepository(jdbc, json, probe);
        }
    }
}
