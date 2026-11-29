package io.github.dinhductai.hookferry.ingestion.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.JsonPath;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.ingestion.TestBroker;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * The service with its relay scheduled, started while RabbitMQ is down: it starts, reports healthy and accepts
 * webhooks over HTTP, keeps their records PENDING, and dispatches all of them once the broker is back.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"hookferry.outbox.scheduled=true", "hookferry.outbox.confirm-timeout=2s"})
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class OutboxRelayLifecycleIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Container
    static final RabbitMQContainer BROKER = TestBroker.newContainer();

    @DynamicPropertySource
    static void connections(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestBroker.registerConnection(BROKER, registry);
    }

    private static final String TOKEN = "test-only-lifecycle-token-0123456789-abcdefgh";
    private static final UUID ENDPOINT = UUID.fromString("4a000000-0000-4000-8000-000000000001");
    private static final String QUEUE = "delivery.events";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @LocalServerPort
    private int port;

    /** Runs before the application starts: the container is up, RabbitMQ inside it is not. */
    @BeforeAll
    static void stopRabbitMqBeforeTheServiceStarts() throws Exception {
        TestBroker.stopBrokerApp(BROKER);
    }

    @Test
    void acceptsWebhooksWhileRabbitMqIsDownAndDispatchesThemAllOnceItIsBack(CapturedOutput output) throws Exception {
        insertActiveEndpoint();
        List<UUID> eventIds = new ArrayList<>();

        try (HttpClient client = HttpClient.newHttpClient()) {
            assertThat(get(client, "/actuator/health").statusCode())
                    .as("healthy without RabbitMQ")
                    .isEqualTo(200);
            for (int i = 0; i < 3; i++) {
                HttpResponse<String> response = post(client, "/hooks/" + TOKEN, "{\"n\":" + i + "}");
                assertThat(response.statusCode()).isEqualTo(200);
                eventIds.add(UUID.fromString(JsonPath.read(response.body(), "$.eventId")));
            }
        }

        await().atMost(Duration.ofSeconds(10))
                .until(() -> count("status = 'PENDING' and last_error = 'CONNECTION_FAILED'") == 3);

        TestBroker.startBrokerApp(BROKER);
        try (Connection direct = TestBroker.directConnection(BROKER)) {
            Channel channel = direct.createChannel();
            channel.exchangeDeclare(Messaging.EVENTS_EXCHANGE, "topic", true);
            channel.queueDeclare(QUEUE, true, false, false, null);
            channel.queueBind(QUEUE, Messaging.EVENTS_EXCHANGE, "event.*");

            // Within the records' backoff: at most a few seconds after the broker returns.
            await().atMost(Duration.ofSeconds(30)).until(() -> count("status = 'DISPATCHED'") == 3);

            assertThat(channel.messageCount(QUEUE)).isEqualTo(3);
        }
        assertThat(jdbc.sql("select event_id from outbox_message")
                        .query(UUID.class)
                        .list())
                .containsExactlyInAnyOrderElementsOf(eventIds);
        assertThat(output.getOut().lines().filter(line -> line.contains("Outbox record dispatched")))
                .as("published on the relay's own thread")
                .hasSize(3)
                .allMatch(line -> line.contains("\"thread\":{\"name\":\"outbox-relay\"}"));
        assertThat(output.getOut()).doesNotContain(TOKEN);
    }

    private long count(String condition) {
        return jdbc.sql("select count(*) from outbox_message where " + condition)
                .query(Long.class)
                .single();
    }

    private void insertActiveEndpoint() throws Exception {
        jdbc.sql("""
                        insert into endpoint_replica (endpoint_id, ingest_token_sha256, source_type, status,
                                                      config_version, synced_at)
                        values (:endpointId, :hash, 'GENERIC', 'ACTIVE', 1, :syncedAt)""")
                .param("endpointId", ENDPOINT)
                .param("hash", MessageDigest.getInstance("SHA-256").digest(TOKEN.getBytes(StandardCharsets.UTF_8)))
                .param("syncedAt", OffsetDateTime.now(ZoneOffset.UTC))
                .update();
    }

    private HttpResponse<String> get(HttpClient client, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(HttpClient client, String path, String body) throws Exception {
        return client.send(
                HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
