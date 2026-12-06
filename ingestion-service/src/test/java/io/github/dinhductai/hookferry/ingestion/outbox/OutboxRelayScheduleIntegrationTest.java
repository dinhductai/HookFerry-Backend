package io.github.dinhductai.hookferry.ingestion.outbox;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.messageIdOf;
import static io.github.dinhductai.hookferry.ingestion.outbox.OutboxFixtures.outboxRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.ingestion.TestBroker;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.intake.WebhookIntake;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The relay and the configuration reconciliation run on their own schedules (TD-19): neither one's slow remote call
 * delays the other. Both schedules are on, with real PostgreSQL and RabbitMQ and a WireMock Management.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "hookferry.outbox.scheduled=true",
            "hookferry.outbox.confirm-timeout=10s",
            "hookferry.config-replica.scheduled=true",
            "hookferry.config-replica.reconcile-interval=1s",
            "hookferry.management.read-timeout=10s"
        })
@Testcontainers
class OutboxRelayScheduleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @RegisterExtension
    static final WireMockExtension MANAGEMENT = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
        registry.add("hookferry.management.url", MANAGEMENT::baseUrl);
        registry.add("hookferry.service-account.token-uri", () -> MANAGEMENT.baseUrl() + TOKEN_PATH);
    }

    private static final String ENDPOINTS = "/internal/v1/ingestion/endpoints";
    private static final String TOKEN_PATH = "/token";
    private static final UUID REPLICATED = UUID.fromString("3a000000-0000-4000-8000-000000000001");
    private static final String QUEUE = "delivery.events";

    private static Connection direct;
    private static Channel channel;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private WebhookIntake intake;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private Clock clock;

    @BeforeAll
    static void connectDirectly() throws Exception {
        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
        channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);
        channel.queueDeclare(QUEUE, true, false, false, null);
        channel.queueBind(QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");
    }

    @AfterAll
    static void disconnect() throws Exception {
        direct.close();
    }

    @BeforeEach
    void managementAnswersAtOnce() {
        MANAGEMENT.resetAll();
        // Keycloak's token endpoint, on the same WireMock.
        MANAGEMENT.stubFor(post(urlEqualTo(TOKEN_PATH))
                .willReturn(okJson("{\"access_token\":\"test-only-access-token\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":300}")));
        MANAGEMENT.stubFor(get(urlEqualTo(ENDPOINTS)).willReturn(okJson(endpoints(1))));
    }

    @Test
    void aSlowManagementDoesNotDelayTheRelay() {
        MANAGEMENT.stubFor(
                get(urlEqualTo(ENDPOINTS)).willReturn(okJson(endpoints(1)).withFixedDelay(8000)));
        MANAGEMENT.resetRequests();
        // Reconciliations never overlap, so once one is waiting for the slow answer, no other one can write.
        await().atMost(Duration.ofSeconds(5))
                .until(() -> !MANAGEMENT
                        .findAll(getRequestedFor(urlEqualTo(ENDPOINTS)))
                        .isEmpty());
        jdbc.sql("truncate endpoint_replica").update();

        UUID messageId = messageIdOf(jdbc, accept("test-correlation_slow-management"));

        await().atMost(Duration.ofSeconds(3))
                .until(() -> "DISPATCHED".equals(outboxRow(jdbc, messageId).get("status")));
        assertThat(jdbc.sql("select count(*) from endpoint_replica")
                        .query(Long.class)
                        .single())
                .as("the reconciliation is still waiting for Management")
                .isZero();
    }

    @Test
    void aSlowBrokerDoesNotDelayReconciliation() {
        // Long enough for a slow reconciliation left by the other test to end.
        await().atMost(Duration.ofSeconds(15)).until(() -> replicatedVersion() == 1);
        UUID warmUp = messageIdOf(jdbc, accept("test-correlation_warm-up"));
        await().atMost(Duration.ofSeconds(5))
                .alias("connection and channel open")
                .until(() -> "DISPATCHED".equals(outboxRow(jdbc, warmUp).get("status")));
        UUID messageId;

        TestBroker.pause(BROKER);
        try {
            messageId = messageIdOf(jdbc, accept("test-correlation_slow-broker"));
            await().atMost(Duration.ofSeconds(5)).until(() -> publisher.unconfirmedCount() == 1);

            MANAGEMENT.stubFor(get(urlEqualTo(ENDPOINTS)).willReturn(okJson(endpoints(2))));

            await().atMost(Duration.ofSeconds(5)).until(() -> replicatedVersion() == 2);
            assertThat(publisher.unconfirmedCount())
                    .as("the relay still waits for its confirm")
                    .isEqualTo(1);
        } finally {
            TestBroker.unpause(BROKER);
        }
        await().atMost(Duration.ofSeconds(10))
                .until(() -> "DISPATCHED".equals(outboxRow(jdbc, messageId).get("status")));
    }

    private UUID accept(String correlationId) {
        return intake.accept(
                OutboxFixtures.webhook(clock.instant(), correlationId, "{}".getBytes(StandardCharsets.UTF_8), null));
    }

    private long replicatedVersion() {
        return jdbc.sql("select coalesce(max(config_version), 0) from endpoint_replica where endpoint_id = :id")
                .param("id", REPLICATED)
                .query(Long.class)
                .single();
    }

    private static String endpoints(long configVersion) {
        return """
                {"endpoints":[{"endpointId":"%s","configVersion":%d,"status":"ACTIVE","sourceType":"GENERIC",\
                "ingestTokenSha256":"%s"}]}""".formatted(REPLICATED, configVersion, "ab".repeat(32));
    }
}
