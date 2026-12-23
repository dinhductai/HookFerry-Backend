package io.github.dinhductai.hookferry.delivery.dispatch;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.dinhductai.hookferry.delivery.MutableClock;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.dispatch.TestRuns.AttemptRow;
import io.github.dinhductai.hookferry.delivery.dispatch.TestRuns.RunRow;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Four workers, starting and stopping, and lease recovery after a restart, against a real PostgreSQL and WireMock. The
 * clock stands still unless a test moves it, so leases expire only when a test says so.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DispatcherLifecycleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @RegisterExtension
    static final WireMockExtension DESTINATION = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(3);

    @DynamicPropertySource
    static void dataSourceAndQuickStops(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        registry.add("hookferry.dispatcher.shutdown-timeout", () -> SHUTDOWN_TIMEOUT.toSeconds() + "s");
        registry.add("hookferry.dispatcher.workers", () -> 4);
        registry.add("hookferry.dispatcher.recovery-interval", () -> "1s");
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

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final JdbcClient jdbc = JdbcClient.create(connection);

    @Autowired
    private Dispatcher dispatcher;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @Autowired
    private MutableClock clock;

    @BeforeEach
    void emptyTablesAndTheClockAtNow() {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
        clock.set(NOW);
    }

    @AfterEach
    void stopTheDispatcherAndCloseTheTestConnection() {
        dispatcher.stop();
        connection.destroy();
    }

    @Test
    void sendsEachRunOnceWithFourWorkersAndLogsEachWithItsOwnCorrelationId(CapturedOutput output) {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(100)));
        Map<UUID, String> correlationByRun = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            String correlationId = "test-correlation_" + i;
            correlationByRun.put(queue(correlationId), correlationId);
        }

        dispatcher.start();

        await().atMost(Duration.ofSeconds(10)).until(() -> runsIn("SUCCEEDED") == correlationByRun.size());
        List<LoggedRequest> requests = DESTINATION.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(20);
        assertThat(requests.stream().map(request -> UUID.fromString(request.getHeader("X-HookFerry-Run-Id"))))
                .containsExactlyInAnyOrderElementsOf(correlationByRun.keySet());
        assertThat(requests)
                .allSatisfy(request ->
                        assertThat(request.getHeader("X-HookFerry-Attempt")).isEqualTo("1"));
        List<String> delivered = output.getOut()
                .lines()
                .filter(line -> line.contains("\"message\":\"Webhook delivered\""))
                .toList();
        assertThat(delivered).hasSize(20);
        correlationByRun.forEach((run, correlationId) -> assertThat(delivered)
                .filteredOn(line -> line.contains("\"runId\":\"" + run + "\""))
                .singleElement()
                .asString()
                .contains("\"correlationId\":\"" + correlationId + "\""));
        assertThat(delivered.stream()
                        .map(line -> line.replaceAll(".*\"thread\":\\{\"name\":\"([^\"]+)\".*", "$1"))
                        .distinct()
                        .toList())
                .as("the worker threads that sent")
                .hasSizeGreaterThan(1)
                .allMatch(name -> name.startsWith("delivery-worker-"));
    }

    @Test
    void stopsOnlyOnceTheRequestsInFlightAreRecordedAndClaimsNothingAfterwards() throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(1500)));
        UUID inFlight = queue("test-correlation_in_flight");
        dispatcher.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> status(inFlight).equals("IN_PROGRESS"));

        long started = System.nanoTime();
        dispatcher.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(SHUTDOWN_TIMEOUT.toMillis());
        assertThat(status(inFlight)).isEqualTo("SUCCEEDED");
        UUID afterStop = queue("test-correlation_after_stop");
        Thread.sleep(500);
        assertThat(status(afterStop)).isEqualTo("QUEUED");
    }

    @Test
    void cancelsRequestsStillInFlightAfterTheTimeoutAndRecoversThemAfterTheRestart(CapturedOutput output)
            throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(8000)));
        UUID runId = queue("test-correlation_interrupted");
        dispatcher.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("IN_PROGRESS"));

        long started = System.nanoTime();
        dispatcher.stop();

        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                .isBetween(SHUTDOWN_TIMEOUT.toMillis(), SHUTDOWN_TIMEOUT.toMillis() + 2000);
        assertThat(output.getOut()).contains("Requests still in flight at shutdown are cancelled");
        assertThat(TestRuns.run(jdbc, runId))
                .extracting(RunRow::status, RunRow::leaseExpiresAt)
                .containsExactly("IN_PROGRESS", NOW.plus(LEASE));
        assertThat(TestRuns.attempts(jdbc, runId))
                .singleElement()
                .extracting(AttemptRow::outcome)
                .isNull();

        DESTINATION.resetAll();
        DESTINATION.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200)));
        clock.set(NOW.plus(LEASE).plusSeconds(1));
        dispatcher.start();

        await().atMost(Duration.ofSeconds(3)).until(() -> status(runId).equals("SUCCEEDED"));
        assertThat(TestRuns.attempts(jdbc, runId))
                .extracting(AttemptRow::number, AttemptRow::outcome, AttemptRow::errorDetail)
                .containsExactly(tuple(1, "INTERRUPTED", "LEASE_EXPIRED"), tuple(2, "SUCCEEDED", null));
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl())))
                .singleElement()
                .extracting(request -> request.getHeader("X-HookFerry-Attempt"))
                .isEqualTo("2");
        assertThat(output.getOut()).contains("Run recovered after its lease expired");
        assertThat(jdbc.sql("select count(*) from delivery_run where status = 'IN_PROGRESS'")
                        .query(Integer.class)
                        .single())
                .isZero();
    }

    @Test
    void recoversAnExpiredRunWhileEveryWorkerIsBusy() {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(5000)));
        List<UUID> busy = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            busy.add(queue("test-correlation_busy_" + i));
        }
        dispatcher.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> runsIn("IN_PROGRESS") == busy.size());

        UUID crashed = queue("test-correlation_crashed");
        jdbc.sql("""
                        update delivery_run set status = 'IN_PROGRESS', attempt_count = 1, lease_expires_at = :expired
                        where run_id = :runId""")
                .param("runId", crashed)
                .param("expired", OffsetDateTime.ofInstant(NOW.minusSeconds(1), ZoneOffset.UTC))
                .update();
        jdbc.sql("""
                        insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at)
                        values (:attemptId, :runId, 1, :startedAt)""")
                .param("attemptId", UUID.randomUUID())
                .param("runId", crashed)
                .param("startedAt", OffsetDateTime.ofInstant(NOW.minus(LEASE), ZoneOffset.UTC))
                .update();

        await().atMost(Duration.ofSeconds(3)).until(() -> status(crashed).equals("QUEUED"));
        assertThat(TestRuns.attempts(jdbc, crashed))
                .singleElement()
                .extracting(AttemptRow::outcome)
                .isEqualTo("INTERRUPTED");
        assertThat(busy).allMatch(run -> status(run).equals("IN_PROGRESS"));

        await().atMost(Duration.ofSeconds(10)).until(() -> status(crashed).equals("SUCCEEDED"));
        assertThat(TestRuns.attempts(jdbc, crashed))
                .extracting(AttemptRow::number)
                .containsExactly(1, 2);
    }

    private UUID queue(String correlationId) {
        return TestRuns.queue(
                events,
                runs,
                TestRuns.event(UUID.randomUUID(), correlationId, TestRuns.HEADERS, new byte[] {1, 2, 3}),
                "http://localhost:" + DESTINATION.getPort() + "/hook",
                NOW.minusSeconds(1));
    }

    private String status(UUID runId) {
        return TestRuns.run(jdbc, runId).status();
    }

    private int runsIn(String status) {
        return jdbc.sql("select count(*) from delivery_run where status = :status")
                .param("status", status)
                .query(Integer.class)
                .single();
    }
}
