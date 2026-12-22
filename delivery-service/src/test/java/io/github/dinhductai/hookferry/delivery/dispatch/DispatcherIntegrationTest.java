package io.github.dinhductai.hookferry.delivery.dispatch;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.zaxxer.hikari.HikariDataSource;
import io.github.dinhductai.hookferry.delivery.MutableClock;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.dispatch.TestRuns.AttemptRow;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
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
 * The dispatcher end to end: a stored run, one worker, a real PostgreSQL and WireMock as the destination. One worker
 * makes what holds during a request observable: nothing else in the application uses the database meanwhile. The
 * allow-list names localhost, the skeleton's mode kept as an option since M1-6, so a test can show its refusal.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "hookferry.dispatcher.allowed-hosts=localhost")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DispatcherIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @RegisterExtension
    static final WireMockExtension DESTINATION = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void dataSourceAndOneWorker(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        registry.add("hookferry.dispatcher.workers", () -> 1);
        // Recovery runs as each test starts the dispatcher, and not again during the test.
        registry.add("hookferry.dispatcher.recovery-interval", () -> "60s");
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
    private static final String TOKEN = "test-only-destination-token";
    private static final String SECRET_HEADER_VALUE = "test-only-secret-header-value";
    private static final String SECRET_COOKIE_VALUE = "test-only-secret-cookie-value";
    private static final String CORRELATION = "test-correlation_dispatch";

    /** Everything Ingestion could have stored, mixed case, with every kind of header that must not be forwarded. */
    private static final List<List<String>> STORED_HEADERS = List.of(
            List.of("Host", "localhost:8092"),
            List.of("Content-Type", "application/vnd.test-only+json; charset=utf-8"),
            List.of("Content-Length", "999"),
            List.of("Connection", "keep-alive, X-Hop-Nominated"),
            List.of("X-Hop-Nominated", "removed"),
            List.of("keep-alive", "timeout=5"),
            List.of("PROXY-CONNECTION", "keep-alive"),
            List.of("Proxy-Authorization", "Basic test-only"),
            List.of("TE", "trailers"),
            List.of("Trailer", "X-Test-Trailer"),
            List.of("Transfer-Encoding", "chunked"),
            List.of("Upgrade", "h2c"),
            List.of("HTTP2-Settings", "AAMAAABkAAQAoAAAAAIAAAAA"),
            List.of("Expect", "100-continue"),
            List.of("x-correlation-id", "test-correlation_incoming"),
            List.of("TraceParent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"),
            List.of("tracestate", "test-only=1"),
            List.of("Baggage", "test-only=1"),
            List.of("X-HookFerry-Run-Id", "spoofed"),
            List.of("x-hookferry-attempt", "99"),
            List.of("Authorization", "Bearer " + SECRET_HEADER_VALUE),
            List.of("Cookie", "test_only_session=" + SECRET_COOKIE_VALUE),
            List.of("X-Test-Only", "first"),
            List.of("cookie", "test_only_second=1"),
            List.of("X-Test-Only", "second"));

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final JdbcClient jdbc = JdbcClient.create(connection);

    @Autowired
    private Dispatcher dispatcher;

    @Autowired
    private EventRepository events;

    @Autowired
    private DeliveryRunRepository runs;

    @Autowired
    private HikariDataSource pool;

    @Autowired
    private MutableClock clock;

    @BeforeEach
    void emptyTablesNoTriggersAndTheClockAtNow() {
        clock.set(NOW);
        jdbc.sql("drop trigger if exists test_only_fail on delivery_run").update();
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
    }

    @AfterEach
    void stopTheDispatcherAndCloseTheTestConnection() {
        dispatcher.stop();
        connection.destroy();
    }

    @Test
    void deliversTheWebhookExactlyAsStoredWithinASecond() {
        DESTINATION.stubFor(post(urlEqualTo("/hooks/test-only?token=" + TOKEN))
                .willReturn(aResponse().withStatus(200)));
        byte[] body = everyByteValue();
        UUID eventId = UUID.randomUUID();
        UUID runId = queue(eventId, STORED_HEADERS, body, destination("/hooks/test-only?token=" + TOKEN));

        dispatcher.start();

        // About a second, as the S8 card says, with room for a cold JVM on a CI runner.
        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("SUCCEEDED"));
        AttemptRow attempt = TestRuns.attempts(jdbc, runId).getFirst();
        assertThat(attempt.outcome()).isEqualTo("SUCCEEDED");
        assertThat(attempt.statusCode()).isEqualTo(200);
        assertThat(attempt.durationMillis()).isNotNull().isNotNegative();
        LoggedRequest received = onlyRequest();
        assertThat(received.getUrl())
                .as("the destination's own query, not the incoming one")
                .isEqualTo("/hooks/test-only?token=" + TOKEN);
        assertThat(received.getBody()).isEqualTo(body);
        assertThat(received.getHeader("Content-Type")).isEqualTo("application/vnd.test-only+json; charset=utf-8");
        assertThat(received.getHeaders().getHeader("X-Test-Only").values()).containsExactly("first", "second");
        assertThat(received.getHeaders().getHeader("Authorization").values())
                .containsExactly("Bearer " + SECRET_HEADER_VALUE);
        assertThat(received.getHeaders().getHeader("X-HookFerry-Event-Id").values())
                .containsExactly(eventId.toString());
        assertThat(received.getHeaders().getHeader("X-HookFerry-Run-Id").values())
                .containsExactly(runId.toString());
        assertThat(received.getHeaders().getHeader("X-HookFerry-Attempt").values())
                .containsExactly("1");
        assertThat(received.getHeaders().getHeader("X-HookFerry-Run-Kind").values())
                .containsExactly("INITIAL");
        assertThat(received.getHeader("Content-Length")).isEqualTo(Integer.toString(body.length));
        // The stored "keep-alive, X-Hop-Nominated" is never forwarded; the client writes its own keep-alive line.
        assertThat(received.getHeaders().getHeader("Connection").values()).containsExactly("keep-alive");
        for (String absent : List.of(
                "X-Hop-Nominated",
                "Keep-Alive",
                "Proxy-Connection",
                "Proxy-Authorization",
                "TE",
                "Trailer",
                "Transfer-Encoding",
                "Upgrade",
                "HTTP2-Settings",
                "Expect",
                "X-Correlation-ID",
                "traceparent",
                "tracestate",
                "baggage",
                "Cookie")) {
            assertThat(received.containsHeader(absent)).as(absent).isFalse();
        }
        assertThat(received.getCookies()).isEmpty();
        assertThat(received.getHeader("Host")).isEqualTo("localhost:" + DESTINATION.getPort());
    }

    @Test
    void failsAClientErrorWithItsExcerptAndNeverSendsAgain() throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(404).withBody("test-only failure")));
        UUID runId = queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1}, destination("/hook"));

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("FAILED"));
        Thread.sleep(1000);
        assertThat(TestRuns.attempts(jdbc, runId)).singleElement().satisfies(attempt -> {
            assertThat(attempt.outcome()).isEqualTo("HTTP_ERROR");
            assertThat(attempt.statusCode()).isEqualTo(404);
            assertThat(attempt.responseExcerpt()).asString().isEqualTo("test-only failure");
        });
        assertThat(status(runId)).isEqualTo("FAILED");
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    void sendsTheSameWebhookAgainOnceItsRetryIsDue() throws Exception {
        DESTINATION.stubFor(post(anyUrl())
                .inScenario("recovers")
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("up"));
        DESTINATION.stubFor(post(anyUrl())
                .inScenario("recovers")
                .whenScenarioStateIs("up")
                .willReturn(aResponse().withStatus(200)));
        UUID runId = queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1, 2}, destination("/hook"));

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2))
                .until(() -> status(runId).equals("QUEUED")
                        && TestRuns.run(jdbc, runId).attemptCount() == 1);
        Thread.sleep(500);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).hasSize(1);

        clock.set(NOW.plusSeconds(11));
        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("SUCCEEDED"));

        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl())))
                .hasSize(2)
                .allSatisfy(request -> {
                    assertThat(request.getBody()).containsExactly(1, 2);
                    assertThat(request.getHeader("X-HookFerry-Run-Id")).isEqualTo(runId.toString());
                })
                .extracting(request -> request.getHeader("X-HookFerry-Attempt"))
                .containsExactlyInAnyOrder("1", "2");
    }

    @Test
    void failsARedirectWithoutFollowingIt() throws Exception {
        DESTINATION.stubFor(post(urlEqualTo("/hook"))
                .willReturn(aResponse().withStatus(302).withHeader("Location", destination("/elsewhere"))));
        DESTINATION.stubFor(
                post(urlEqualTo("/elsewhere")).willReturn(aResponse().withStatus(200)));
        UUID runId = queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1}, destination("/hook"));

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("FAILED"));
        Thread.sleep(500);
        AttemptRow attempt = TestRuns.attempts(jdbc, runId).getFirst();
        assertThat(attempt.outcome()).isEqualTo("HTTP_ERROR");
        assertThat(attempt.statusCode()).isEqualTo(302);
        assertThat(onlyRequest().getUrl()).isEqualTo("/hook");
    }

    @Test
    void blocksAHostOutsideTheAllowListWithoutAnyRequest() throws Exception {
        UUID runId = queue(
                UUID.randomUUID(),
                TestRuns.HEADERS,
                new byte[] {1},
                "http://127.0.0.1:" + DESTINATION.getPort() + "/hook?token=" + TOKEN);

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("FAILED"));
        AttemptRow attempt = TestRuns.attempts(jdbc, runId).getFirst();
        assertThat(attempt.outcome()).isEqualTo("BLOCKED");
        assertThat(attempt.errorDetail()).isEqualTo("HOST_NOT_ALLOWED");
        assertThat(attempt.durationMillis()).isNull();
        Thread.sleep(300);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void blocksAHeaderThatCannotBeSentUnchangedWithoutAnyRequest() throws Exception {
        UUID runId =
                queue(UUID.randomUUID(), List.of(List.of("X-Test-Only", "café")), new byte[] {1}, destination("/hook"));

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("FAILED"));
        assertThat(TestRuns.attempts(jdbc, runId).getFirst().errorDetail()).isEqualTo("UNSENDABLE_HEADER");
        Thread.sleep(300);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void holdsNoConnectionTransactionOrLockWhileTheRequestIsInFlight() throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(2500)));
        UUID runId = queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1}, destination("/hook"));

        dispatcher.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> status(runId).equals("IN_PROGRESS"));
        Thread.sleep(500);

        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(jdbc.sql("""
                        select count(*) from pg_stat_activity
                        where datname = current_database() and pid <> pg_backend_pid()
                          and backend_type = 'client backend'
                          and state in ('active', 'idle in transaction', 'idle in transaction (aborted)')""").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("""
                        select count(*) from pg_locks l join pg_class c on c.oid = l.relation
                        where c.relname in ('delivery_run', 'delivery_attempt') and l.pid <> pg_backend_pid()""").query(Integer.class).single()).isZero();
        // The run's row can be updated at once while its request is in flight: no lock waits on it.
        try (Connection connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement settings = connection.createStatement();
                PreparedStatement update = connection.prepareStatement(
                        "update delivery_run set next_attempt_at = next_attempt_at where run_id = ?")) {
            settings.execute("set lock_timeout = '1s'");
            update.setObject(1, runId);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
        assertThat(status(runId)).isEqualTo("IN_PROGRESS");

        await().atMost(Duration.ofSeconds(5)).until(() -> status(runId).equals("SUCCEEDED"));
    }

    @Test
    void waitsWithoutAnAttemptWhileTheDestinationIsUnknown() throws Exception {
        UUID runId = queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1}, null);

        dispatcher.start();

        await().atMost(Duration.ofSeconds(2))
                .until(() -> TestRuns.run(jdbc, runId).nextAttemptAt().equals(NOW.plusSeconds(60)));
        assertThat(TestRuns.run(jdbc, runId).status()).isEqualTo("QUEUED");
        assertThat(TestRuns.run(jdbc, runId).attemptCount()).isZero();
        assertThat(TestRuns.attempts(jdbc, runId)).isEmpty();
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void logsEachRunWithItsOwnCorrelationIdAndNothingSensitive(CapturedOutput output) {
        DESTINATION.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(200)));
        UUID first = queue(
                UUID.randomUUID(),
                STORED_HEADERS,
                "test-only-body-marker".getBytes(StandardCharsets.UTF_8),
                destination("/a?token=" + TOKEN));
        dispatcher.start();
        await().atMost(Duration.ofSeconds(2)).until(() -> status(first).equals("SUCCEEDED"));
        // A failing claim right after: its warning must not carry the previous run's correlation ID.
        jdbc.sql("""
                        create or replace function test_only_fail() returns trigger language plpgsql as $$
                        begin raise exception 'test-only failure'; end $$""").update();
        jdbc.sql("create trigger test_only_fail before update on delivery_run for each row"
                        + " execute function test_only_fail()")
                .update();
        queue(UUID.randomUUID(), TestRuns.HEADERS, new byte[] {1}, destination("/b"));

        await().atMost(Duration.ofSeconds(3)).until(() -> output.getOut().contains("Claiming a run failed"));

        String delivered = line(output, "Webhook delivered");
        assertThat(delivered)
                .contains("\"correlationId\":\"" + CORRELATION + "\"")
                .contains("\"runId\":\"" + first + "\"")
                .contains("\"statusCode\":200");
        assertThat(line(output, "Claiming a run failed")).doesNotContain("correlationId");
        assertThat(output.getOut())
                .doesNotContain(TOKEN)
                .doesNotContain(SECRET_HEADER_VALUE)
                .doesNotContain(SECRET_COOKIE_VALUE)
                .doesNotContain("test-only-body-marker")
                .doesNotContain("test-only failure");
    }

    private UUID queue(UUID eventId, List<List<String>> headers, byte[] body, String destination) {
        return TestRuns.queue(
                events, runs, TestRuns.event(eventId, CORRELATION, headers, body), destination, NOW.minusSeconds(1));
    }

    private String status(UUID runId) {
        return TestRuns.run(jdbc, runId).status();
    }

    private static String destination(String pathAndQuery) {
        return "http://localhost:" + DESTINATION.getPort() + pathAndQuery;
    }

    private static LoggedRequest onlyRequest() {
        List<LoggedRequest> requests = DESTINATION.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        return requests.getFirst();
    }

    private static String line(CapturedOutput output, String message) {
        return output.getOut()
                .lines()
                .filter(line -> line.contains("\"message\":\"" + message))
                .findFirst()
                .orElseThrow();
    }

    private static byte[] everyByteValue() {
        byte[] body = new byte[1024];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) (i * 7);
        }
        return body;
    }
}
