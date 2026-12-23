package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.MutableClock;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.ExpiredRun;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Claim;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Recorded;
import io.github.dinhductai.hookferry.delivery.dispatch.TestRuns.AttemptRow;
import io.github.dinhductai.hookferry.delivery.dispatch.TestRuns.RunRow;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.CancelReason;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Claiming, recording and lease recovery, one transaction each, against a real PostgreSQL and a clock tests move. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class RunDispatchStoreIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(NOW);
        }
    }

    private static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(60);
    private static final String DESTINATION = "http://localhost:8099/test-only-hook?token=test-only";
    private static final String REPLICA_DESTINATION = "http://localhost:8099/test-only-replica";

    private static final AttemptResult UNAVAILABLE = AttemptResult.responded(503, 1, List.of(), new byte[0], null);
    private static final List<Duration> SCHEDULE = List.of(
            Duration.ofSeconds(10),
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(6));

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final JdbcClient jdbc = JdbcClient.create(connection);
    private final ExecutorService threads = Executors.newCachedThreadPool();

    @Autowired
    private RunDispatchStore store;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @Autowired
    private MutableClock clock;

    @Autowired
    private TransactionTemplate transactions;

    @BeforeEach
    void emptyTablesNoTriggersAndTheClockAtNow() {
        jdbc.sql("drop trigger if exists test_only_fail on delivery_attempt").update();
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
        jdbc.sql("""
                        create or replace function test_only_fail() returns trigger language plpgsql as $$
                        begin raise exception 'test-only failure'; end $$""").update();
        clock.set(NOW);
    }

    @AfterEach
    void stopThreadsAndCloseTheTestConnection() {
        threads.shutdownNow();
        connection.destroy();
    }

    @Test
    void isCalledThroughItsTransactionalProxy() {
        assertThat(AopUtils.isAopProxy(store)).isTrue();
    }

    @Test
    void claimsTheEarliestDueRunAndCommitsItsAttemptWithALease() {
        UUID later = queue(DESTINATION, NOW.minusSeconds(1));
        UUID earliest = queue(DESTINATION, NOW.minusSeconds(2));

        ClaimedAttempt claimed = started(store.claimNext());

        assertThat(claimed.runId()).isEqualTo(earliest);
        assertThat(claimed.attemptNumber()).isEqualTo(1);
        assertThat(claimed.destinationUrl()).isEqualTo(DESTINATION);
        assertThat(claimed.runKind()).isEqualTo("INITIAL");
        assertThat(claimed.headers()).isEqualTo(TestRuns.HEADERS);
        assertThat(claimed.body()).containsExactly(1, 2, 3);
        assertThat(TestRuns.run(jdbc, earliest))
                .isEqualTo(new RunRow("IN_PROGRESS", 1, NOW.plus(LEASE), NOW.minusSeconds(2), null, DESTINATION));
        assertThat(TestRuns.attempts(jdbc, earliest))
                .containsExactly(new AttemptRow(1, NOW, null, null, null, null, null, null, null));
        assertThat(TestRuns.run(jdbc, later).status()).isEqualTo("QUEUED");
    }

    @Test
    void claimsNothingBeforeItIsDueAndNothingThatIsNotQueued() {
        queue(DESTINATION, NOW.plusMillis(1));
        UUID finished = queue(DESTINATION, NOW.minusSeconds(1));
        jdbc.sql("update delivery_run set status = 'SUCCEEDED' where run_id = :runId")
                .param("runId", finished)
                .update();

        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void claimsOneAtATimeSoThatNoTwoTakeTheSameRunOrPlace() throws Exception {
        UUID first = queue(DESTINATION, NOW.minusSeconds(2));
        UUID second = queue(DESTINATION, NOW.minusSeconds(1));
        CountDownLatch claimedButNotCommitted = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);

        Future<UUID> holder = threads.submit(() -> transactions.execute(status -> {
            UUID runId = started(store.claimNext()).runId();
            claimedButNotCommitted.countDown();
            await(finish);
            return runId;
        }));
        await(claimedButNotCommitted);
        Future<Claim> other = threads.submit(store::claimNext);
        Thread.sleep(300);
        assertThat(other.isDone()).as("waits for the first claim to commit").isFalse();
        finish.countDown();

        assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(first);
        assertThat(started(other.get(5, TimeUnit.SECONDS)).runId()).isEqualTo(second);
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void claimsEveryRunExactlyOnceUnderConcurrentWorkers() throws Exception {
        Set<UUID> queued = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            queued.add(queueElsewhere(NOW.minusMillis(i)));
        }
        List<UUID> claimed = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> workers = new ArrayList<>();
        for (int worker = 0; worker < 4; worker++) {
            workers.add(threads.submit(() -> {
                while (store.claimNext() instanceof Claim.Started started) {
                    claimed.add(started.attempt().runId());
                }
            }));
        }
        for (Future<?> worker : workers) {
            worker.get(30, TimeUnit.SECONDS);
        }

        assertThat(claimed).hasSize(40).doesNotHaveDuplicates();
        assertThat(Set.copyOf(claimed)).isEqualTo(queued);
        assertThat(jdbc.sql("select count(*) from delivery_attempt where attempt_number = 1")
                        .query(Integer.class)
                        .single())
                .isEqualTo(40);
    }

    @Test
    void startsNoMoreAttemptsThanTheEndpointsLimitAndTakesOtherEndpointsRunsMeanwhile() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        set("max_concurrent_attempts", 2);
        for (int i = 0; i < 4; i++) {
            queue(DESTINATION, NOW.minusSeconds(10));
        }
        UUID elsewhere = queueElsewhere(NOW.minusSeconds(1));
        ClaimedAttempt first = started(store.claimNext());
        started(store.claimNext());

        assertThat(started(store.claimNext()).runId())
                .as("a later run, but its endpoint has a free place")
                .isEqualTo(elsewhere);
        assertThat(store.claimNext()).isEqualTo(new Claim.None());

        store.record(first, UNAVAILABLE);
        started(store.claimNext());
        assertThat(store.claimNext()).isEqualTo(new Claim.None());

        set("max_concurrent_attempts", 3);
        started(store.claimNext());
    }

    @Test
    void keepsThePlaceOfAnInterruptedAttemptUntilItsLeaseEnds() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        set("max_concurrent_attempts", 1);
        UUID interrupted = queue(DESTINATION, NOW.minusSeconds(2));
        queue(DESTINATION, NOW.minusSeconds(1));
        started(store.claimNext());

        // As after a crash: nothing records the attempt.
        clock.set(NOW.plus(LEASE).minusMillis(1));
        store.recoverExpired();
        assertThat(store.claimNext()).isEqualTo(new Claim.None());

        clock.set(NOW.plus(LEASE));
        assertThat(store.recoverExpired()).extracting(ExpiredRun::runId).containsExactly(interrupted);
        started(store.claimNext());
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void findsTheNextRunInTheIndexHoweverManyOfABusyEndpointWait() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        jdbc.sql("""
                        with stored as (
                            insert into event (event_id, endpoint_id, received_at, correlation_id, headers, body,
                                               body_size, body_sha256)
                            select gen_random_uuid(), :endpointId, now(), 'test-correlation_plan', '[]', '\\x7b7d', 2,
                                   sha256('\\x7b7d')
                            from generate_series(1, 10000)
                            returning event_id, endpoint_id
                        )
                        insert into delivery_run (run_id, event_id, endpoint_id, kind, status, next_attempt_at,
                                                  created_at, lease_expires_at)
                        select gen_random_uuid(), event_id, endpoint_id, 'INITIAL',
                               case when row_number() over () <= 5 then 'IN_PROGRESS' else 'QUEUED' end,
                               cast(:now as timestamptz) - interval '1 h', cast(:now as timestamptz) - interval '1 h',
                               case when row_number() over () <= 5 then cast(:now as timestamptz) + interval '60 s' end
                        from stored""")
                .param("endpointId", TestEvents.ENDPOINT)
                .param("now", NOW.atOffset(ZoneOffset.UTC))
                .update();
        UUID elsewhere = queueElsewhere(NOW.minusSeconds(1));
        jdbc.sql("analyze event, delivery_run, endpoint_replica").update();

        String plan = String.join(
                "\n",
                jdbc.sql("explain " + DispatchRepository.FIND_NEXT_DUE)
                        .param("now", NOW.atOffset(ZoneOffset.UTC))
                        .param("defaultLimit", 5)
                        .query(String.class)
                        .list());

        assertThat(plan).contains("waiting_runs_of_endpoint").doesNotContain("Seq Scan on delivery_run");
        assertThat(started(store.claimNext()).runId()).isEqualTo(elsewhere);
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void rollsTheWholeClaimBackIfAnyOfItFails() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        failOn("before insert");

        assertThatThrownBy(store::claimNext).isInstanceOf(DataAccessException.class);

        assertThat(TestRuns.run(jdbc, runId))
                .isEqualTo(new RunRow("QUEUED", 0, null, NOW.minusSeconds(1), null, DESTINATION));
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();
    }

    @Test
    void recordsTheAttemptAndFinishesItsRunTogether() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt claimed = started(store.claimNext());
        clock.set(NOW.plusSeconds(2));

        Recorded recorded = store.record(
                claimed,
                AttemptResult.responded(
                        200, 150, List.of(List.of("content-type", "text/plain")), new byte[] {9}, null));

        assertThat(recorded).isEqualTo(Recorded.SUCCEEDED);
        assertThat(TestRuns.run(jdbc, runId))
                .isEqualTo(new RunRow("SUCCEEDED", 1, null, NOW.minusSeconds(1), NOW.plusSeconds(2), DESTINATION));
        AttemptRow attempt = TestRuns.attempts(jdbc, runId).getFirst();
        assertThat(attempt.outcome()).isEqualTo("SUCCEEDED");
        assertThat(attempt.statusCode()).isEqualTo(200);
        assertThat(attempt.durationMillis()).isEqualTo(150);
        assertThat(attempt.finishedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThat(attempt.responseHeaders()).isEqualTo("[[\"content-type\", \"text/plain\"]]");
        assertThat(attempt.responseExcerpt()).containsExactly(9);
        assertThat(attempt.errorDetail()).isNull();
    }

    @Test
    void finishesTheRunAsFailedWhenTryingAgainCannotHelpAndNeverQueuesItAgain() {
        List<AttemptResult> failures = List.of(
                AttemptResult.responded(404, 10, List.of(), new byte[] {1}, null),
                AttemptResult.responded(302, 10, List.of(), new byte[0], null),
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.TLS_CERTIFICATE_INVALID, 3),
                AttemptResult.blocked(ErrorDetail.HOST_NOT_ALLOWED));
        for (AttemptResult failure : failures) {
            UUID runId = queue(DESTINATION, NOW.minusSeconds(1));

            store.record(started(store.claimNext()), failure);

            assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("FAILED");
            AttemptRow attempt = TestRuns.attempts(jdbc, runId).getFirst();
            assertThat(attempt.outcome()).isEqualTo(failure.outcome().name());
            assertThat(attempt.errorDetail())
                    .isEqualTo(
                            failure.errorDetail() == null
                                    ? null
                                    : failure.errorDetail().name());
        }
        clock.set(NOW.plus(LEASE).plusSeconds(60));
        assertThat(store.recoverExpired()).isEmpty();
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void retriesOnTheApprovedScheduleAndEndsExhausted() {
        UUID runId = queue(DESTINATION, NOW);
        Instant now = NOW;
        for (Duration wait : SCHEDULE) {
            assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.RETRYING);

            RunRow waiting = TestRuns.run(jdbc, runId);
            assertThat(waiting.status()).isEqualTo("QUEUED");
            assertThat(waiting.leaseExpiresAt()).isNull();
            assertThat(waiting.finishedAt()).isNull();
            assertThat(Duration.between(now, waiting.nextAttemptAt()).toMillis())
                    .isBetween(wait.toMillis() * 9 / 10, wait.toMillis() * 11 / 10);
            clock.set(waiting.nextAttemptAt().minusMillis(1));
            assertThat(store.claimNext()).isEqualTo(new Claim.None());
            now = waiting.nextAttemptAt();
            clock.set(now);
        }

        assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.EXHAUSTED);

        RunRow exhausted = TestRuns.run(jdbc, runId);
        assertThat(exhausted.status()).isEqualTo("EXHAUSTED");
        assertThat(exhausted.attemptCount()).isEqualTo(7);
        assertThat(exhausted.finishedAt()).isEqualTo(now);
        assertThat(TestRuns.attempts(jdbc, runId)).hasSize(7).allMatch(attempt -> attempt.statusCode() == 503);
        clock.set(now.plus(Duration.ofDays(1)));
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void followsTheEndpointsNumberOfAttemptsAsItIsWhenAnAttemptEnds() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        set("max_attempts", 2);
        UUID runId = queue(DESTINATION, NOW);
        assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.RETRYING);

        // Raised while the run waits for what would have been its last attempt.
        set("max_attempts", 20);
        clock.set(TestRuns.run(jdbc, runId).nextAttemptAt());
        assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.RETRYING);

        // Lowered below what it has used: its next failure is its last.
        set("max_attempts", 1);
        clock.set(TestRuns.run(jdbc, runId).nextAttemptAt());
        assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.EXHAUSTED);
        assertThat(TestRuns.attempts(jdbc, runId)).hasSize(3);
    }

    @Test
    void givesAnAttemptTheEndpointsTimeoutAsItIsWhenTheAttemptStarts() {
        queue(DESTINATION, NOW);
        queue(DESTINATION, NOW);
        assertThat(started(store.claimNext()).timeout()).as("default").isEqualTo(Duration.ofSeconds(10));

        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        set("timeout_seconds", 30);
        assertThat(started(store.claimNext()).timeout()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void endsARunWhoseNextAttemptWouldStartMoreThan72HoursAfterItsFirst() {
        UUID runId = queue(DESTINATION, NOW);
        store.record(started(store.claimNext()), UNAVAILABLE);
        // As after Delivery was stopped for three days.
        clock.set(NOW.plus(Duration.ofHours(72)));

        assertThat(store.record(started(store.claimNext()), UNAVAILABLE)).isEqualTo(Recorded.EXHAUSTED);
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("EXHAUSTED");
    }

    private void set(String setting, int value) {
        jdbc.sql("update endpoint_replica set " + setting + " = :value")
                .param("value", value)
                .update();
    }

    @Test
    void stopsAtTheFirstSuccess() {
        UUID runId = queue(DESTINATION, NOW);
        for (int i = 0; i < 2; i++) {
            store.record(started(store.claimNext()), UNAVAILABLE);
            clock.set(TestRuns.run(jdbc, runId).nextAttemptAt());
        }

        assertThat(store.record(
                        started(store.claimNext()), AttemptResult.responded(200, 1, List.of(), new byte[0], null)))
                .isEqualTo(Recorded.SUCCEEDED);

        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("SUCCEEDED");
        assertThat(TestRuns.attempts(jdbc, runId))
                .extracting(AttemptRow::outcome)
                .containsExactly("HTTP_ERROR", "HTTP_ERROR", "SUCCEEDED");
    }

    @Test
    void waitsAsLongAsRetryAfterAsks() {
        UUID runId = queue(DESTINATION, NOW);

        store.record(
                started(store.claimNext()),
                AttemptResult.responded(429, 1, List.of(List.of("retry-after", "30")), new byte[0], null));

        assertThat(TestRuns.run(jdbc, runId).nextAttemptAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void countsNoInterruptedAttemptAsOneOfTheAllowedOnes() {
        UUID runId = queue(DESTINATION, NOW);
        started(store.claimNext());
        clock.set(NOW.plus(LEASE));
        store.recoverExpired();

        store.record(started(store.claimNext()), UNAVAILABLE);

        // The first wait of the schedule, not the second.
        assertThat(TestRuns.run(jdbc, runId).nextAttemptAt())
                .isBetween(NOW.plus(LEASE).plusSeconds(9), NOW.plus(LEASE).plusSeconds(11));
    }

    @Test
    void givesUpARunInterruptedTenTimes() {
        UUID runId = queue(DESTINATION, NOW);
        for (int i = 1; i <= RunDispatchStore.MAX_INTERRUPTIONS; i++) {
            assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("QUEUED");
            started(store.claimNext());
            clock.set(NOW.plus(LEASE.multipliedBy(i)));
            assertThat(store.recoverExpired())
                    .extracting(ExpiredRun::interruptions)
                    .containsExactly(i);
        }

        RunRow failed = TestRuns.run(jdbc, runId);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.leaseExpiresAt()).isNull();
        assertThat(failed.finishedAt()).isEqualTo(NOW.plus(LEASE.multipliedBy(10)));
        assertThat(TestRuns.attempts(jdbc, runId))
                .hasSize(10)
                .allMatch(attempt -> "INTERRUPTED".equals(attempt.outcome()));
        assertThat(store.claimNext()).isEqualTo(new Claim.None());
    }

    @Test
    void cancelsInsteadOfRetryingWhenTheEndpointChangedDuringTheAttempt() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        UUID runId = queue(DESTINATION, NOW);
        ClaimedAttempt claimed = started(store.claimNext());
        jdbc.sql("update endpoint_replica set status = 'DISABLED'").update();

        assertThat(store.record(claimed, UNAVAILABLE)).isEqualTo(Recorded.CANCELLED);

        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("CANCELLED");
        assertThat(cancelReason(runId)).isEqualTo("ENDPOINT_DISABLED");
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().statusCode()).isEqualTo(503);
    }

    @Test
    void cancelsARunWhoseEndpointStaysUnknownForADay() {
        UUID runId = queue(null, NOW);
        clock.set(NOW.plus(Duration.ofHours(24)).minusMillis(1));
        assertThat(store.claimNext()).isInstanceOf(Claim.Deferred.class);

        clock.set(NOW.plus(Duration.ofHours(24)).plusSeconds(60));
        assertThat(store.claimNext()).isInstanceOf(Claim.Cancelled.class);

        assertThat(cancelReason(runId)).isEqualTo("ENDPOINT_UNKNOWN");
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();
    }

    @Test
    void keepsTheClaimRecoverableIfRecordingFails() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt claimed = started(store.claimNext());
        failOn("before update");

        assertThatThrownBy(() -> store.record(claimed, AttemptResult.responded(200, 1, List.of(), new byte[0], null)))
                .isInstanceOf(DataAccessException.class);

        assertThat(TestRuns.run(jdbc, runId))
                .isEqualTo(new RunRow("IN_PROGRESS", 1, NOW.plus(LEASE), NOW.minusSeconds(1), null, DESTINATION));
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().outcome()).isNull();
        jdbc.sql("drop trigger test_only_fail on delivery_attempt").update();
        clock.set(NOW.plus(LEASE));
        assertThat(store.recoverExpired()).extracting(ExpiredRun::runId).containsExactly(runId);
    }

    @Test
    void recoversARunOnlyOnceItsLeaseHasExpiredAndStartsTheNextAttempt() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        started(store.claimNext());

        clock.set(NOW.plus(LEASE).minusMillis(1));
        assertThat(store.recoverExpired()).isEmpty();
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("IN_PROGRESS");

        clock.set(NOW.plus(LEASE));
        assertThat(store.recoverExpired()).extracting(ExpiredRun::runId).containsExactly(runId);

        assertThat(TestRuns.run(jdbc, runId))
                .isEqualTo(new RunRow("QUEUED", 1, null, NOW.plus(LEASE), null, DESTINATION));
        assertThat(TestRuns.attempts(jdbc, runId))
                .containsExactly(new AttemptRow(
                        1, NOW, NOW.plus(LEASE), "INTERRUPTED", null, null, null, null, "LEASE_EXPIRED"));
        ClaimedAttempt next = started(store.claimNext());
        assertThat(next.attemptNumber()).isEqualTo(2);
        assertThat(TestRuns.attempts(jdbc, runId))
                .extracting(AttemptRow::number)
                .containsExactly(1, 2);
        assertThat(store.recoverExpired()).isEmpty();
    }

    @Test
    void discardsTheResultOfAWorkerWhoseRunWasRecovered() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt stale = started(store.claimNext());
        clock.set(NOW.plus(LEASE));
        store.recoverExpired();

        Recorded recorded = store.record(stale, AttemptResult.responded(200, 1, List.of(), new byte[0], null));

        assertThat(recorded).isEqualTo(Recorded.STALE);
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("QUEUED");
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().outcome()).isEqualTo("INTERRUPTED");
    }

    @Test
    void discardsTheResultOfAWorkerWhoseRunHasANewerAttempt() {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt stale = started(store.claimNext());
        clock.set(NOW.plus(LEASE));
        store.recoverExpired();
        ClaimedAttempt current = started(store.claimNext());

        assertThat(store.record(stale, AttemptResult.responded(200, 1, List.of(), new byte[0], null)))
                .isEqualTo(Recorded.STALE);
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("IN_PROGRESS");
        assertThat(TestRuns.attempts(jdbc, runId))
                .extracting(AttemptRow::outcome)
                .containsExactly("INTERRUPTED", null);

        assertThat(store.record(current, AttemptResult.responded(404, 1, List.of(), new byte[0], null)))
                .isEqualTo(Recorded.FAILED);
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("FAILED");
        assertThat(TestRuns.attempts(jdbc, runId))
                .extracting(AttemptRow::outcome)
                .containsExactly("INTERRUPTED", "HTTP_ERROR");
    }

    @Test
    void skipsARunWhoseOutcomeIsBeingRecordedAndThenLeavesItFinished() throws Exception {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt claimed = started(store.claimNext());
        clock.set(NOW.plus(LEASE));
        CountDownLatch recordingNotCommitted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);

        Future<Recorded> recording = threads.submit(() -> transactions.execute(status -> {
            Recorded recorded = store.record(claimed, AttemptResult.responded(200, 1, List.of(), new byte[0], null));
            recordingNotCommitted.countDown();
            await(commit);
            return recorded;
        }));
        await(recordingNotCommitted);

        assertThat(store.recoverExpired())
                .as("the locked run is skipped, not waited for")
                .isEmpty();
        commit.countDown();
        assertThat(recording.get(5, TimeUnit.SECONDS)).isEqualTo(Recorded.SUCCEEDED);
        assertThat(store.recoverExpired()).isEmpty();
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("SUCCEEDED");
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().outcome()).isEqualTo("SUCCEEDED");
    }

    @Test
    void makesARecordingThatWaitedForRecoveryStale() throws Exception {
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));
        ClaimedAttempt claimed = started(store.claimNext());
        clock.set(NOW.plus(LEASE));
        CountDownLatch recoveredNotCommitted = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);

        Future<List<ExpiredRun>> recovery = threads.submit(() -> transactions.execute(status -> {
            List<ExpiredRun> recovered = store.recoverExpired();
            recoveredNotCommitted.countDown();
            await(commit);
            return recovered;
        }));
        await(recoveredNotCommitted);
        CompletableFuture<Recorded> recording = CompletableFuture.supplyAsync(
                () -> store.record(claimed, AttemptResult.responded(200, 1, List.of(), new byte[0], null)), threads);
        Thread.sleep(300);
        assertThat(recording).as("waits for the recovery's lock").isNotDone();
        commit.countDown();

        assertThat(recovery.get(5, TimeUnit.SECONDS)).hasSize(1);
        assertThat(recording.get(5, TimeUnit.SECONDS)).isEqualTo(Recorded.STALE);
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("QUEUED");
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().outcome()).isEqualTo("INTERRUPTED");
    }

    @Test
    void recoversEachRunOnceWhenRecoveriesRunAtTheSameTime() throws Exception {
        for (int i = 0; i < 30; i++) {
            queueElsewhere(NOW.minusSeconds(1));
            started(store.claimNext());
        }
        clock.set(NOW.plus(LEASE));
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<ExpiredRun>>> recoveries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            recoveries.add(threads.submit(() -> {
                await(start);
                return store.recoverExpired();
            }));
        }
        start.countDown();

        List<UUID> recovered = new ArrayList<>();
        for (Future<List<ExpiredRun>> recovery : recoveries) {
            recovery.get(10, TimeUnit.SECONDS).forEach(run -> recovered.add(run.runId()));
        }
        assertThat(recovered).hasSize(30).doesNotHaveDuplicates();
        assertThat(jdbc.sql("select count(*) from delivery_attempt where outcome = 'INTERRUPTED'")
                        .query(Integer.class)
                        .single())
                .isEqualTo(30);
    }

    @Test
    void recoversInBatches() {
        for (int i = 0; i < RunDispatchStore.RECOVERY_BATCH + 5; i++) {
            queueElsewhere(NOW.minusSeconds(1));
            started(store.claimNext());
        }
        clock.set(NOW.plus(LEASE));

        assertThat(store.recoverExpired()).hasSize(RunDispatchStore.RECOVERY_BATCH);
        assertThat(store.recoverExpired()).hasSize(5);
        assertThat(store.recoverExpired()).isEmpty();
    }

    @Test
    void defersARunWithoutDestinationWithoutStartingAnAttemptUntilTheReplicaHasIt() {
        UUID runId = queue(null, NOW.minusSeconds(1));

        assertThat(store.claimNext()).isInstanceOf(Claim.Deferred.class);
        assertThat(TestRuns.run(jdbc, runId)).isEqualTo(new RunRow("QUEUED", 0, null, NOW.plusSeconds(60), null, null));
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();
        assertThat(store.claimNext()).as("not due again yet").isEqualTo(new Claim.None());

        clock.set(NOW.plusSeconds(60));
        assertThat(store.claimNext()).isInstanceOf(Claim.Deferred.class);
        assertThat(TestRuns.run(jdbc, runId).nextAttemptAt()).isEqualTo(NOW.plusSeconds(120));
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();

        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", REPLICA_DESTINATION);
        clock.set(NOW.plusSeconds(120));
        ClaimedAttempt claimed = started(store.claimNext());

        assertThat(claimed.destinationUrl()).isEqualTo(REPLICA_DESTINATION);
        assertThat(claimed.attemptNumber()).isEqualTo(1);
        assertThat(TestRuns.run(jdbc, runId).destinationUrl())
                .as("the snapshot")
                .isEqualTo(REPLICA_DESTINATION);
    }

    @Test
    void sendsToTheSnapshotWhileTheReplicaHoldsTheSameDestination() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", DESTINATION);
        queue(DESTINATION, NOW.minusSeconds(1));

        assertThat(started(store.claimNext()).destinationUrl()).isEqualTo(DESTINATION);
    }

    @Test
    void cancelsARunWhoseDestinationIsNoLongerTheEndpoints() {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, "ACTIVE", REPLICA_DESTINATION);
        UUID runId = queue(DESTINATION, NOW.minusSeconds(1));

        Claim claim = store.claimNext();

        assertThat(claim).isInstanceOf(Claim.Cancelled.class);
        assertThat(((Claim.Cancelled) claim).reason()).isEqualTo(CancelReason.DESTINATION_CHANGED);
        assertThat(TestRuns.run(jdbc, runId))
                .isEqualTo(new RunRow("CANCELLED", 0, null, NOW.minusSeconds(1), NOW, DESTINATION));
        assertThat(cancelReason(runId)).isEqualTo("DESTINATION_CHANGED");
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();
        assertThat(claim.toString()).doesNotContain("test-only-hook", "test-only-replica");
    }

    @ParameterizedTest
    @CsvSource({"DISABLED, ENDPOINT_DISABLED", "DELETED, ENDPOINT_DELETED"})
    void cancelsARunWhoseEndpointIsNoLongerActive(String status, String reason) {
        TestEvents.replicate(jdbc, TestEvents.ENDPOINT, status, DESTINATION);
        UUID withSnapshot = queue(DESTINATION, NOW.minusSeconds(2));
        UUID withoutSnapshot = queue(null, NOW.minusSeconds(1));

        assertThat(store.claimNext()).isInstanceOf(Claim.Cancelled.class);
        assertThat(store.claimNext()).isInstanceOf(Claim.Cancelled.class);
        assertThat(store.claimNext()).isEqualTo(new Claim.None());

        assertThat(cancelReason(withSnapshot)).isEqualTo(reason);
        assertThat(cancelReason(withoutSnapshot)).isEqualTo(reason);
        assertThat(TestRuns.run(jdbc, withoutSnapshot).destinationUrl()).isNull();
    }

    private String cancelReason(UUID runId) {
        return jdbc.sql("select cancel_reason from delivery_run where run_id = :runId")
                .param("runId", runId)
                .query(String.class)
                .single();
    }

    @Test
    void neverNamesTheDestinationOrTheBody() {
        queue(DESTINATION, NOW.minusSeconds(1));

        assertThat(started(store.claimNext()).toString()).doesNotContain("test-only-hook", "token");
    }

    private UUID queue(@Nullable String destination, Instant createdAt) {
        return TestRuns.queue(
                events,
                runs,
                TestRuns.event(UUID.randomUUID(), "test-correlation_1", TestRuns.HEADERS, new byte[] {1, 2, 3}),
                destination,
                createdAt);
    }

    /** A run of another endpoint, which the replica does not hold. */
    private UUID queueElsewhere(Instant createdAt) {
        return TestRuns.queue(
                events,
                runs,
                TestRuns.event(
                        UUID.randomUUID(), UUID.randomUUID(), "test-correlation_2", TestRuns.HEADERS, new byte[] {1}),
                DESTINATION,
                createdAt);
    }

    private void failOn(String timing) {
        jdbc.sql("create trigger test_only_fail " + timing
                        + " on delivery_attempt for each row execute function test_only_fail()")
                .update();
    }

    private static ClaimedAttempt started(Claim claim) {
        assertThat(claim).isInstanceOf(Claim.Started.class);
        return ((Claim.Started) claim).attempt();
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("A test thread waited too long");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
