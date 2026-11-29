package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_ENDPOINT;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.rows;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.config.ConfigReconciler;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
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

/**
 * Accepted webhooks over real HTTP, against a real PostgreSQL. Management is never reachable here (the test profile
 * points it at a closed port), so every request relies on the local replica alone.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class WebhookAcceptanceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final int ONE_MIB = 1024 * 1024;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @Autowired
    private ConfigReconciler reconciler;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @Test
    void answers200WithTheEventIdOfTheStoredEventAndItsPendingOutboxRecord() throws Exception {
        byte[] body = "{\"action\":\"opened\"}".getBytes(StandardCharsets.UTF_8);
        Instant before = Instant.now();

        HttpResponse<String> response = post(ACTIVE_TOKEN, "application/json", body, Map.of());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        UUID eventId = UUID.fromString(JsonPath.read(response.body(), "$.eventId"));
        Map<String, Object> event = IntakeFixtures.event(jdbc, eventId);
        assertThat(event)
                .containsEntry("endpoint_id", ACTIVE_ENDPOINT)
                .containsEntry("content_type", "application/json")
                .containsEntry("source_ip", "127.0.0.1")
                .containsEntry(
                        "correlation_id",
                        response.headers().firstValue("X-Correlation-ID").orElseThrow());
        Instant receivedAt = jdbc.sql("select received_at from intake_event where event_id = :id")
                .param("id", eventId)
                .query(Timestamp.class)
                .single()
                .toInstant();
        assertThat(receivedAt).isBetween(before.minusMillis(1), Instant.now());
        assertThat(IntakeFixtures.outboxOf(jdbc, eventId))
                .containsEntry("message_type", "event.accepted")
                .containsEntry("status", "PENDING")
                .containsEntry("publish_attempts", 0);
        assertThat(rows(jdbc, "intake_event")).isOne();
        assertThat(rows(jdbc, "outbox_message")).isOne();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bodies")
    void storesAnyBodyByteForByteWithItsSizeAndHash(String name, String contentType, byte[] body) throws Exception {
        HttpResponse<String> response = post(ACTIVE_TOKEN, contentType, body, Map.of());

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> event = IntakeFixtures.event(jdbc, eventIdOf(response));
        assertThat((byte[]) event.get("body")).isEqualTo(body);
        assertThat(event.get("body_size")).isEqualTo(body.length);
        assertThat((byte[]) event.get("body_sha256")).isEqualTo(IntakeFixtures.sha256(body));
        assertThat(event.get("content_type")).isEqualTo(contentType);
    }

    static Stream<Arguments> bodies() {
        byte[] everyByte = new byte[256];
        IntStream.range(0, 256).forEach(value -> everyByte[value] = (byte) value);
        return Stream.of(
                Arguments.of("empty", null, new byte[0]),
                Arguments.of("binary, every byte value", "application/octet-stream", everyByte),
                Arguments.of("form-encoded", "application/x-www-form-urlencoded", utf8("a=1&a=2&b=%20+x&c")),
                Arguments.of("malformed JSON", "application/json", utf8("{\"action\": \"opened\",")),
                Arguments.of(
                        "multipart",
                        "multipart/form-data; boundary=test-boundary",
                        utf8("--test-boundary\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n1\r\n"
                                + "--test-boundary--\r\n")),
                Arguments.of("UTF-8 text", "text/plain; charset=utf-8", utf8("Grüße, 世界 🚀")),
                Arguments.of("XML with a declared charset", "application/xml; charset=ISO-8859-1", new byte[] {
                    '<', 'a', '>', (byte) 0xe9, '<', '/', 'a', '>'
                }));
    }

    @Test
    void acceptsABodyOfExactlyTheLimit() throws Exception {
        byte[] body = new byte[ONE_MIB];
        new Random(42).nextBytes(body);

        HttpResponse<String> response = post(ACTIVE_TOKEN, "application/octet-stream", body, Map.of());

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> event = IntakeFixtures.event(jdbc, eventIdOf(response));
        assertThat(event.get("body_size")).isEqualTo(ONE_MIB);
        assertThat((byte[]) event.get("body_sha256")).isEqualTo(IntakeFixtures.sha256(body));
    }

    @Test
    void acceptsAChunkedBodyOfExactlyTheLimit() throws Exception {
        byte[] body = new byte[ONE_MIB];
        new Random(7).nextBytes(body);

        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n"
                        + "Connection: close\r\n",
                RawHttp.chunked(body));

        assertThat(response.status()).isEqualTo(200);
        UUID eventId = UUID.fromString(JsonPath.read(response.body(), "$.eventId"));
        assertThat((byte[]) IntakeFixtures.event(jdbc, eventId).get("body")).isEqualTo(body);
    }

    @Test
    void storesTheRawQueryStringAndEveryHeaderLineButTrustsNoForwardedAddress() throws Exception {
        byte[] body = utf8("{}");

        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + "?b=2&a=1&a=%2F&empty= HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "X-Repeated: first\r\n"
                        + "X-Other: other\r\n"
                        + "x-repeated: second\r\n"
                        + "X-Forwarded-For: 203.0.113.9\r\n"
                        + "Forwarded: for=203.0.113.9\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: 2\r\n"
                        + "Connection: close\r\n",
                body);

        assertThat(response.status()).isEqualTo(200);
        Map<String, Object> event =
                IntakeFixtures.event(jdbc, UUID.fromString(JsonPath.read(response.body(), "$.eventId")));
        assertThat(event).containsEntry("query_string", "b=2&a=1&a=%2F&empty=").containsEntry("source_ip", "127.0.0.1");
        // Tomcat groups lines by name, in the order each name first arrived: the second X-Repeated line moves up.
        assertThat(event.get("headers"))
                .isEqualTo("[[\"Host\", \"localhost\"], [\"X-Repeated\", \"first\"], [\"X-Repeated\", \"second\"],"
                        + " [\"X-Other\", \"other\"], [\"X-Forwarded-For\", \"203.0.113.9\"],"
                        + " [\"Forwarded\", \"for=203.0.113.9\"], [\"Content-Type\", \"application/json\"],"
                        + " [\"Content-Length\", \"2\"], [\"Connection\", \"close\"]]");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "provider-delivery_42",
                "not valid!",
                "a-value-of-sixty-five-characters-is-one-too-long-0123456789abcdef"
            })
    void storesTheCorrelationIdItAnswersWith(String incoming) throws Exception {
        HttpResponse<String> response =
                post(ACTIVE_TOKEN, "application/json", utf8("{}"), Map.of("X-Correlation-ID", incoming));

        String answered = response.headers().firstValue("X-Correlation-ID").orElseThrow();
        assertThat(IntakeFixtures.event(jdbc, eventIdOf(response))).containsEntry("correlation_id", answered);
        if (incoming.equals("provider-delivery_42")) {
            assertThat(answered).isEqualTo(incoming);
        } else {
            assertThat(UUID.fromString(answered)).isNotNull();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                TRACEPARENT,
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
                "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "garbage"
            })
    void storesOnlyAValidTraceparentAndAcceptsTheWebhookEitherWay(String traceparent) throws Exception {
        HttpResponse<String> response =
                post(ACTIVE_TOKEN, "application/json", utf8("{}"), Map.of("traceparent", traceparent));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(IntakeFixtures.outboxOf(jdbc, eventIdOf(response)).get("traceparent"))
                .isEqualTo(traceparent.equals(TRACEPARENT) ? TRACEPARENT : null);
    }

    @Test
    void dropsTwoTraceparentLines() throws Exception {
        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\ntraceparent: " + TRACEPARENT
                        + "\r\ntraceparent: " + TRACEPARENT + "\r\nContent-Length: 0\r\nConnection: close\r\n",
                new byte[0]);

        assertThat(response.status()).isEqualTo(200);
        UUID eventId = UUID.fromString(JsonPath.read(response.body(), "$.eventId"));
        assertThat(IntakeFixtures.outboxOf(jdbc, eventId).get("traceparent")).isNull();
    }

    @Test
    void answersInJsonEvenWhenTheProviderAcceptsNoJson() throws Exception {
        HttpResponse<String> response = post(ACTIVE_TOKEN, "text/plain", utf8("hello"), Map.of("Accept", "text/html"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(rows(jdbc, "intake_event")).isOne();
    }

    @Test
    void acceptsWebhooksWhileManagementIsUnreachable() throws Exception {
        ConfigReconciler.Outcome reconciliation = reconciler.reconcile();

        HttpResponse<String> response = post(ACTIVE_TOKEN, "application/json", utf8("{}"), Map.of());

        assertThat(reconciliation).as("Management is down").isEqualTo(ConfigReconciler.Outcome.FAILED);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(rows(jdbc, "intake_event")).isOne();
    }

    @Test
    void logsNeitherTheTokenNorTheQueryNorAHeaderValueNorTheBody(CapturedOutput output) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + port + "/hooks/" + ACTIVE_TOKEN + "?secret=test-only-query"))
                        .header("Authorization", "Bearer test-only-header-secret")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"secret\":\"test-only-body\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(output)
                .contains("Webhook accepted", eventIdOf(response).toString())
                .doesNotContain(ACTIVE_TOKEN, "test-only-query", "test-only-header-secret", "test-only-body");
    }

    private HttpResponse<String> post(String token, String contentType, byte[] body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/hooks/" + token))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static UUID eventIdOf(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return UUID.fromString(JsonPath.read(response.body(), "$.eventId"));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
