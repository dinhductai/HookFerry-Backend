package io.github.dinhductai.hookferry.delivery.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.PATH;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.TOKEN_PATH;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.destination;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.endpoint;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.listInEpoch;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.tokenAnswer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.config.EndpointChangedV1;
import io.github.dinhductai.hookferry.delivery.TestBroker;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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
 * The {@code endpoint.changed} consumer (M1-5) against a real PostgreSQL and RabbitMQ, with a WireMock that stands in
 * for Management and Keycloak. The consumer handles one message at a time, so a second message being applied shows
 * that the first was settled.
 */
@SpringBootTest
@Testcontainers
class EndpointChangedConsumerIntegrationTest {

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
        registry.add("hookferry.config-replica.listening", () -> "true");
        registry.add("hookferry.config-replica.notification-retry-delay", () -> "200ms");
    }

    private static final UUID EPOCH_1 = UUID.fromString("e1000000-0000-4000-8000-000000000001");
    private static final UUID EPOCH_2 = UUID.fromString("e2000000-0000-4000-8000-000000000002");
    private static final UUID A = UUID.fromString("1a000000-0000-4000-8000-000000000001");
    private static final UUID B = UUID.fromString("1b000000-0000-4000-8000-000000000002");
    private static final String DEST_A = destination("a");
    private static final String DEST_B = destination("b");
    private static final Duration WAIT = Duration.ofSeconds(15);

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private ConfigReconciler reconciler;

    private Connection direct;
    private Channel channel;

    @BeforeEach
    void replicaInEpochOneAndBrokerReady() throws Exception {
        jdbc.sql("truncate endpoint_replica").update();
        jdbc.sql("truncate config_epoch").update();
        MANAGEMENT.resetAll();
        MANAGEMENT.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(okJson(tokenAnswer(300))));
        list(EPOCH_1, endpoint(A, 1, "ACTIVE", DEST_A), endpoint(B, 1, "ACTIVE", DEST_B));
        reconciler.reconcile();
        direct = TestBroker.directConnection(BROKER);
        channel = direct.createChannel();
        // The consumer's container declares the queue when it connects.
        await().atMost(WAIT).ignoreExceptions().until(() -> {
            try (Channel probe = direct.createChannel()) {
                return probe.consumerCount(Messaging.DELIVERY_CONFIG_QUEUE) == 1;
            }
        });
    }

    @AfterEach
    void closeConnection() throws Exception {
        direct.close();
    }

    @Test
    void appliesTheChangedEndpointAtOnce() throws Exception {
        view(A, 2, "DISABLED", DEST_A, EPOCH_1);

        publish(changed(A, 2));

        await().atMost(WAIT).until(() -> status(A).equals("DISABLED 2"));
        MANAGEMENT.verify(getRequestedFor(urlEqualTo(PATH + "/" + A))
                .withHeader("X-Correlation-ID", equalTo("test-correlation-1")));
    }

    @Test
    void ignoresAnOlderVersion() throws Exception {
        view(A, 1, "DELETED", DEST_A, EPOCH_1);
        view(B, 2, "DISABLED", DEST_B, EPOCH_1);

        publish(changed(A, 1));
        publish(changed(B, 2));

        await().atMost(WAIT).until(() -> status(B).equals("DISABLED 2"));
        assertThat(status(A)).isEqualTo("ACTIVE 1");
    }

    @Test
    void acknowledgesAnEndpointManagementNoLongerHas() throws Exception {
        MANAGEMENT.stubFor(
                get(urlEqualTo(PATH + "/" + A)).willReturn(aResponse().withStatus(404)));
        view(B, 2, "DISABLED", DEST_B, EPOCH_1);

        publish(changed(A, 2));
        publish(changed(B, 2));

        await().atMost(WAIT).until(() -> status(B).equals("DISABLED 2"));
        assertThat(status(A)).isEqualTo("ACTIVE 1");
    }

    @Test
    void dropsAnUnreadableMessage() throws Exception {
        view(B, 2, "DISABLED", DEST_B, EPOCH_1);

        publish("{\"schemaVersion\":2,\"endpointId\":\"" + A + "\"}");
        publish("not json");
        publish(changed(B, 2));

        await().atMost(WAIT).until(() -> status(B).equals("DISABLED 2"));
        MANAGEMENT.verify(0, getRequestedFor(urlEqualTo(PATH + "/" + A)));
    }

    @Test
    void retriesWhileManagementFails() throws Exception {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH + "/" + A))
                .inScenario("outage")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("back"));
        MANAGEMENT.stubFor(get(urlEqualTo(PATH + "/" + A))
                .inScenario("outage")
                .whenScenarioStateIs("back")
                .willReturn(okJson(viewJson(A, 2, "DISABLED", DEST_A, EPOCH_1))));

        publish(changed(A, 2));

        await().atMost(WAIT).until(() -> status(A).equals("DISABLED 2"));
        MANAGEMENT.verify(2, getRequestedFor(urlEqualTo(PATH + "/" + A)));
    }

    @Test
    void reconcilesTheWholeReplicaWhenTheViewComesFromAnotherEpoch() throws Exception {
        view(A, 1, "ACTIVE", DEST_A, EPOCH_2);
        list(EPOCH_2, endpoint(A, 1, "ACTIVE", DEST_A));

        publish(changed(A, 1));

        // A tombstone of a replaced replica has config_version 0: its old version counted in the other epoch.
        await().atMost(WAIT).until(() -> status(B).equals("DELETED 0"));
        assertThat(jdbc.sql("select epoch from config_epoch").query(UUID.class).single())
                .isEqualTo(EPOCH_2);
    }

    private void publish(String body) throws Exception {
        AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                .messageId(UUID.randomUUID().toString())
                .type(EndpointChangedV1.MESSAGE_TYPE)
                .contentType(Messaging.CONTENT_TYPE)
                .deliveryMode(2)
                .headers(Map.of(Messaging.CORRELATION_ID_HEADER, "test-correlation-1"))
                .build();
        channel.basicPublish(
                Messaging.CONFIG_EXCHANGE,
                EndpointChangedV1.ROUTING_KEY,
                true,
                properties,
                body.getBytes(StandardCharsets.UTF_8));
    }

    private static String changed(UUID endpointId, long configVersion) {
        return """
                {"schemaVersion":1,"messageId":"%s","messageType":"endpoint.changed",\
                "occurredAt":"2026-12-15T10:00:00Z","correlationId":"test-correlation-1",\
                "endpointId":"%s","configVersion":%d}""".formatted(UUID.randomUUID(), endpointId, configVersion);
    }

    private static void list(UUID epoch, String... endpoints) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(listInEpoch(epoch, endpoints))));
    }

    private static void view(UUID endpointId, long configVersion, String status, String destinationUrl, UUID epoch) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH + "/" + endpointId))
                .willReturn(okJson(viewJson(endpointId, configVersion, status, destinationUrl, epoch))));
    }

    private static String viewJson(
            UUID endpointId, long configVersion, String status, String destinationUrl, UUID epoch) {
        String view = endpoint(endpointId, configVersion, status, destinationUrl);
        return view.substring(0, view.length() - 1) + ",\"configurationEpoch\":\"" + epoch + "\"}";
    }

    private String status(UUID endpointId) {
        return jdbc.sql("select status || ' ' || config_version from endpoint_replica where endpoint_id = :id")
                .param("id", endpointId)
                .query(String.class)
                .single();
    }
}
