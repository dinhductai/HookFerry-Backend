package io.github.dinhductai.hookferry.ingestion.status;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.TestTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The pending-ingestion status (M1-9): the PENDING outbox records, for the operator's token only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class IngestionStatusIntegrationTest {

    private static final String STATUS = "/api/ingestion/status";

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    static final WireMockServer KEYS = TestTokens.startKeyServer();

    @DynamicPropertySource
    static void dataSourceAndKeys(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestTokens.register(KEYS, registry);
    }

    @AfterAll
    static void stopKeys() {
        KEYS.stop();
    }

    @LocalServerPort
    private int port;

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @BeforeEach
    void emptyOutbox() {
        jdbc.sql("delete from outbox_message").update();
        jdbc.sql("delete from intake_event").update();
    }

    @Test
    void reportsNothingWaitingWhenTheOutboxIsEmpty() throws Exception {
        HttpResponse<String> response = get(STATUS, "Bearer " + TestTokens.operatorToken());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(response.body(), "$.pendingCount")).isZero();
        assertThat(JsonPath.<Object>read(response.body(), "$.oldestPendingSince"))
                .isNull();
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
    }

    @Test
    void countsOnlyPendingRecordsAndNamesTheOldest() throws Exception {
        OffsetDateTime oldest = OffsetDateTime.of(2026, 12, 18, 15, 0, 0, 0, ZoneOffset.UTC);
        insert("PENDING", oldest.plusMinutes(2));
        insert("PENDING", oldest);
        insert("DISPATCHED", oldest.minusMinutes(5));

        HttpResponse<String> response = get(STATUS, "Bearer " + TestTokens.operatorToken());

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(JsonPath.<Integer>read(response.body(), "$.pendingCount")).isEqualTo(2);
        assertThat(JsonPath.<String>read(response.body(), "$.oldestPendingSince"))
                .isEqualTo("2026-12-18T15:00:00Z");
    }

    @Test
    void exposesTheOutboxAsMetricsWithoutAToken() throws Exception {
        insert("PENDING", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2));

        HttpResponse<String> response = get("/actuator/prometheus", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body())
                .contains("hookferry_outbox_pending 1.0")
                .containsPattern("hookferry_outbox_oldest_age_seconds 1[0-9]{2}\\.");
    }

    @Test
    void refusesARequestWithoutAToken() throws Exception {
        HttpResponse<String> response = get(STATUS, null);

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:unauthenticated");
    }

    @Test
    void refusesATokenForAnotherAudience() throws Exception {
        String token = TestTokens.sign(TestTokens.operatorClaims()
                .audience(List.of("hookferry-delivery", "hookferry-management"))
                .build());

        assertThat(get(STATUS, "Bearer " + token).statusCode()).isEqualTo(401);
    }

    @Test
    void refusesATokenWithoutTheAdminRole() throws Exception {
        String token = TestTokens.sign(TestTokens.operatorClaims()
                .claim("realm_access", Map.of("roles", List.of("offline_access")))
                .build());

        HttpResponse<String> response = get(STATUS, "Bearer " + token);

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:forbidden");
    }

    @Test
    void leavesTheWebhookPathWithoutTokenChecks() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/hooks/" + "x".repeat(43)))
                                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:endpoint-not-found");
    }

    private void insert(String status, OffsetDateTime createdAt) {
        UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        insert into intake_event (event_id, endpoint_id, received_at, correlation_id, headers, body_size,
                                                  body_sha256)
                        values (:eventId, :endpointId, :at, 'test', '[]'::jsonb, 0, '\\x00')
                        """)
                .param("eventId", eventId)
                .param("endpointId", UUID.randomUUID())
                .param("at", createdAt)
                .update();
        jdbc.sql("""
                        insert into outbox_message (message_id, event_id, message_type, status, next_attempt_at,
                                                    created_at)
                        values (:messageId, :eventId, 'event.accepted', :status, :at, :at)
                        """)
                .param("messageId", UUID.randomUUID())
                .param("eventId", eventId)
                .param("status", status)
                .param("at", createdAt)
                .update();
    }

    private HttpResponse<String> get(String path, @Nullable String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET();
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
