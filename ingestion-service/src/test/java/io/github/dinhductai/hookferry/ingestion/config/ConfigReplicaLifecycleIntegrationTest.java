package io.github.dinhductai.hookferry.ingestion.config;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.PATH;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.endpoint;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.list;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.sha256Hex;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.github.dinhductai.hookferry.ingestion.IngestionServiceApplication;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.config.ConfigReconciler.Outcome;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Starts and stops the whole application, as a restart would, to check what the replica and its schedule do around
 * startup and while Management is down.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ConfigReplicaLifecycleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    /** Counts requests as soon as WireMock has matched them, before any delayed answer is sent. */
    private static final RequestsReceived REQUESTS_RECEIVED = new RequestsReceived();

    @RegisterExtension
    static final WireMockExtension MANAGEMENT = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().extensions(REQUESTS_RECEIVED))
            .build();

    private static final UUID A = UUID.fromString("1a000000-0000-4000-8000-000000000001");
    private static final String HASH_A = sha256Hex("test-only-token-a");

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @BeforeEach
    void startFromAnEmptyDatabase() {
        jdbc.sql("drop schema public cascade").update();
        jdbc.sql("create schema public").update();
        MANAGEMENT.resetAll();
        // Keycloak's token endpoint, on the same WireMock: always up here, so only Management's state matters.
        MANAGEMENT.stubFor(
                post(urlEqualTo(IngestionAnswers.TOKEN_PATH)).willReturn(okJson(IngestionAnswers.tokenAnswer(300))));
    }

    @Test
    void keepsTheReplicaAcrossARestartWhileManagementIsDown(CapturedOutput output) throws IOException {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(list(endpoint(A, 4, "ACTIVE", HASH_A)))));
        try (ConfigurableApplicationContext first = start(MANAGEMENT.baseUrl())) {
            assertThat(first.getBean(ConfigReconciler.class).reconcile()).isEqualTo(Outcome.SUCCEEDED);
        }
        String beforeRestart = replica();

        Outcome whileDown;
        try (ConfigurableApplicationContext restarted = start(closedPortUrl())) {
            whileDown = restarted.getBean(ConfigReconciler.class).reconcile();
        }

        assertThat(beforeRestart).isEqualTo(A + " 4 ACTIVE");
        assertThat(whileDown).isEqualTo(Outcome.FAILED);
        assertThat(replica()).isEqualTo(beforeRestart);
        assertThat(output)
                .contains(
                        "\"reason\":\"UNREACHABLE\"",
                        "keeping the last applied configuration",
                        "\"replicaEndpoints\":1")
                .doesNotContain(HASH_A);
    }

    @Test
    void startsWithAnEmptyReplicaWhenManagementIsDownOnTheFirstStart(CapturedOutput output) throws IOException {
        Outcome outcome;
        try (ConfigurableApplicationContext context = start(closedPortUrl())) {
            outcome = context.getBean(ConfigReconciler.class).reconcile();
        }

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).isEmpty();
        assertThat(output).contains("no configuration has been applied yet", "\"replicaState\":\"EMPTY\"");
    }

    @Test
    void runsTheFirstReconciliationInTheBackgroundWithoutDelayingStartup() throws InterruptedException {
        // Management takes 30 s to answer, and the read timeout allows 60 s. A start that waited for the first
        // reconciliation would take at least 30 s.
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(okJson(list(endpoint(A, 1, "ACTIVE", HASH_A))).withFixedDelay(30_000)));
        CountDownLatch received = REQUESTS_RECEIVED.expect(1);

        ConfigurableApplicationContext context = assertTimeoutPreemptively(
                Duration.ofSeconds(20),
                () -> start(
                        MANAGEMENT.baseUrl(),
                        "--hookferry.config-replica.scheduled=true",
                        "--hookferry.management.read-timeout=60s"));
        try {
            assertThat(received.await(20, TimeUnit.SECONDS))
                    .as("the schedule starts a reconciliation on its own, right after startup")
                    .isTrue();
            assertThat(replica()).as("the answer is still on its way").isEmpty();
        } finally {
            context.close();
        }
    }

    private static ConfigurableApplicationContext start(String managementUrl, String... settings) {
        String[] arguments = Stream.of(
                        TestDatabase.dataSourceArguments(POSTGRES),
                        new String[] {
                            "--server.port=0",
                            "--hookferry.management.url=" + managementUrl,
                            "--hookferry.service-account.token-uri=" + MANAGEMENT.baseUrl()
                                    + IngestionAnswers.TOKEN_PATH
                        },
                        settings)
                .flatMap(Stream::of)
                .toArray(String[]::new);
        return new SpringApplicationBuilder(IngestionServiceApplication.class).run(arguments);
    }

    /** A loopback URL that refuses connections: the port was free a moment ago and nothing listens on it. */
    private static String closedPortUrl() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return "http://127.0.0.1:" + socket.getLocalPort();
        }
    }

    private String replica() {
        return String.join(
                "\n",
                jdbc.sql("select endpoint_id, config_version, status from endpoint_replica order by endpoint_id")
                        .query((row, rowNumber) -> row.getString("endpoint_id") + " " + row.getLong("config_version")
                                + " " + row.getString("status"))
                        .list());
    }

    private static final class RequestsReceived implements ServeEventListener {

        private volatile CountDownLatch latch = new CountDownLatch(0);

        CountDownLatch expect(int requests) {
            latch = new CountDownLatch(requests);
            return latch;
        }

        /** Counts Management's calls only, not the token requests before them. */
        @Override
        public void afterMatch(ServeEvent serveEvent, Parameters parameters) {
            if (serveEvent.getRequest().getUrl().equals(PATH)) {
                latch.countDown();
            }
        }

        @Override
        public String getName() {
            return "requests-received";
        }
    }
}
