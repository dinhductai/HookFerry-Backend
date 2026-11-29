package io.github.dinhductai.hookferry.management.internalapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The internal API and its security over real HTTP, against a real PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class InternalApiIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final UUID PROJECT_ID = UUID.fromString("3f1b8c52-7d0e-4a6f-9b1c-2e8d4f6a0b13");
    private static final UUID ACTIVE_ID = UUID.fromString("5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51");
    private static final UUID DELETED_ID = UUID.fromString("9e4f1a3b-6c2d-4e5f-8a7b-1c0d2e3f4a92");
    private static final String INGEST_TOKEN = "test-only-ingest-token";
    /** printf %s test-only-ingest-token | sha256sum */
    private static final String INGEST_TOKEN_SHA256 =
            "50089b62e3e055198ea7a9b04b597203e56cc6a080b90aeb0a5a532922138910";

    private static final String INGESTION_LIST = "/internal/v1/ingestion/endpoints";
    private static final String DELIVERY_LIST = "/internal/v1/delivery/endpoints";

    @LocalServerPort
    private int port;

    @Value("${hookferry.internal-api.token}")
    private String internalToken;

    @Autowired
    private ProjectRepository projects;

    @Autowired
    private EndpointRepository endpoints;

    /** Idempotent, so every test can call it: the upsert changes nothing once the rows exist. */
    @BeforeEach
    void storeEndpoints() {
        projects.insertIfAbsent(PROJECT_ID, "Test project");
        endpoints.upsert(new EndpointSettings(
                ACTIVE_ID,
                PROJECT_ID,
                "Active endpoint",
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                INGEST_TOKEN,
                "http://localhost:8099/hook"));
        endpoints.upsert(new EndpointSettings(
                DELETED_ID,
                PROJECT_ID,
                "Deleted endpoint",
                SourceType.GENERIC,
                EndpointStatus.DELETED,
                "test-only-other-ingest-token",
                "http://localhost:8099/deleted"));
    }

    @Test
    void ingestionViewListsEveryEndpointWithOnlyTheHashOfItsToken() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST, bearer(internalToken));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.endpoints[*].endpointId"))
                .contains(ACTIVE_ID.toString(), DELETED_ID.toString());
        assertThat(entry(response.body(), ACTIVE_ID)).containsExactlyEntriesOf(expectedIngestionView());
        assertThat(response.body())
                .doesNotContain(INGEST_TOKEN, "test-only-other-ingest-token", "destinationUrl", "8099");
    }

    @Test
    void ingestionViewOfOneEndpoint() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST + "/" + ACTIVE_ID, bearer(internalToken));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
                .containsExactlyEntriesOf(expectedIngestionView());
    }

    @Test
    void deliveryViewListsEveryEndpointWithItsDestinationAndNothingOfItsToken() throws Exception {
        HttpResponse<String> response = get(DELIVERY_LIST, bearer(internalToken));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(response.body(), "$.endpoints[*].status"))
                .contains("ACTIVE", "DELETED");
        assertThat(entry(response.body(), ACTIVE_ID)).containsExactlyEntriesOf(expectedDeliveryView());
        assertThat(response.body()).doesNotContain("ingestToken", INGEST_TOKEN, INGEST_TOKEN_SHA256);
    }

    @Test
    void deliveryViewOfOneEndpoint() throws Exception {
        HttpResponse<String> response = get(DELIVERY_LIST + "/" + ACTIVE_ID, bearer(internalToken));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
                .containsExactlyEntriesOf(expectedDeliveryView());
    }

    @ParameterizedTest
    @ValueSource(strings = {INGESTION_LIST, DELIVERY_LIST})
    void answersAnUnknownEndpointIdWith404(String list) throws Exception {
        HttpResponse<String> response = get(list + "/" + UUID.randomUUID(), bearer(internalToken));

        assertProblem(response, 404, "urn:hookferry:problem:endpoint-not-found");
        assertThat(JsonPath.<String>read(response.body(), "$.detail")).isEqualTo("No endpoint has this ID.");
    }

    @ParameterizedTest
    @ValueSource(strings = {INGESTION_LIST, DELIVERY_LIST})
    void answersAMalformedEndpointIdWith400(String list) throws Exception {
        HttpResponse<String> response = get(list + "/not-a-uuid", bearer(internalToken));

        assertProblem(response, 400, "urn:hookferry:problem:bad-request");
    }

    static Stream<Arguments> requestsWithoutTheInternalToken() {
        // The test token from src/test/resources/config/application.yaml, altered or sent the wrong way.
        String token = "test-only-internal-token-not-a-secret-0123456789";
        List<@Nullable String> authorizations = new ArrayList<>(List.of(
                "Bearer wrong",
                "Bearer " + token + "x",
                "Bearer " + token.substring(1),
                "Bearer  " + token,
                "Basic " + Base64.getEncoder().encodeToString(("internal:" + token).getBytes()),
                token));
        authorizations.add(null);
        List<String> paths = List.of(
                INGESTION_LIST, INGESTION_LIST + "/" + ACTIVE_ID, DELIVERY_LIST, DELIVERY_LIST + "/" + ACTIVE_ID);
        return paths.stream()
                .flatMap(path -> authorizations.stream().map(authorization -> Arguments.of(path, authorization)));
    }

    @ParameterizedTest
    @MethodSource("requestsWithoutTheInternalToken")
    void answersTheInternalApiWith401WithoutTheToken(String path, @Nullable String authorization) throws Exception {
        HttpResponse<String> response = get(path, authorization);

        assertProblem(response, 401, "urn:hookferry:problem:unauthorized");
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(response.body()).doesNotContain("endpoints", "8099");
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/html", "application/xml"})
    void refusesWithoutTheTokenWhateverTheClientAccepts(String accept) throws Exception {
        HttpResponse<String> withoutToken =
                send(request("GET", INGESTION_LIST, null).header("Accept", accept));
        HttpResponse<String> deniedPath =
                send(request("GET", "/actuator/env", bearer(internalToken)).header("Accept", accept));

        assertThat(withoutToken.statusCode()).isEqualTo(401);
        assertThat(deniedPath.statusCode()).isEqualTo(403);
        assertThat(withoutToken.body()).doesNotContain("endpoints");
    }

    @Test
    void acceptsTheSchemeNameInAnyCase() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST, "bearer " + internalToken);

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /",
        "GET, /error",
        "GET, /login",
        "POST, /logout",
        "GET, /actuator",
        "GET, /actuator/env",
        "GET, /actuator/info",
        "GET, /internal/v1/other",
        "GET, /internal/v1/ingestion/endpoints/5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51/extra",
        "POST, /internal/v1/ingestion/endpoints",
        "PUT, /internal/v1/delivery/endpoints/5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51",
        "DELETE, /internal/v1/delivery/endpoints/5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51"
    })
    void deniesEveryPathWithoutARule(String method, String path) throws Exception {
        HttpResponse<String> withoutToken = send(method, path, null);
        HttpResponse<String> withToken = send(method, path, bearer(internalToken));

        assertProblem(withoutToken, 401, "urn:hookferry:problem:unauthorized");
        assertProblem(withToken, 403, "urn:hookferry:problem:forbidden");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"})
    void servesHealthWithoutAToken(String path) throws Exception {
        HttpResponse<String> response = get(path, null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("UP");
    }

    @Test
    void keepsNoSessionAndSendsSecurityHeaders() throws Exception {
        HttpResponse<String> authenticated = get(INGESTION_LIST, bearer(internalToken));
        HttpResponse<String> refused = get(INGESTION_LIST, null);

        for (HttpResponse<String> response : List.of(authenticated, refused)) {
            assertThat(response.headers().allValues("Set-Cookie")).isEmpty();
            assertThat(response.headers().firstValue("X-Content-Type-Options")).hasValue("nosniff");
            assertThat(response.headers().firstValue("Cache-Control"))
                    .hasValueSatisfying(value -> assertThat(value).contains("no-store"));
        }
    }

    /**
     * S1 finding: the container's error dispatch ran without the correlation ID. Spring Security's firewall refuses a
     * path with a semicolon before Spring MVC sees it, so the error page answers it.
     */
    @ParameterizedTest
    @CsvSource(
            value = {"error-dispatch-check_1", "NULL"},
            nullValues = "NULL")
    void answersAnErrorPageProblemWithTheRequestsCorrelationId(@Nullable String incomingId) throws Exception {
        String path = INGESTION_LIST + ";jsessionid=abc";
        HttpRequest.Builder request = request("GET", path, bearer(internalToken));
        if (incomingId != null) {
            request.header("X-Correlation-ID", incomingId);
        }

        HttpResponse<String> response = send(request);

        assertProblem(response, 400, "urn:hookferry:problem:bad-request");
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo(path);
        if (incomingId != null) {
            assertThat(JsonPath.<String>read(response.body(), "$.correlationId"))
                    .isEqualTo(incomingId);
        }
    }

    @Test
    void neverLogsATokenItReceives(CapturedOutput output) throws Exception {
        get(INGESTION_LIST, bearer(internalToken));
        get(INGESTION_LIST, bearer("test-only-wrong-token-0123456789abcdef0123456789"));
        get(DELIVERY_LIST + "/" + UUID.randomUUID(), bearer(internalToken));

        assertThat(output)
                .doesNotContain(internalToken, "test-only-wrong-token", INGEST_TOKEN, INGEST_TOKEN_SHA256, "8099");
        assertThat(POSTGRES.getLogs()).doesNotContain(internalToken, INGEST_TOKEN);
    }

    private static Map<String, Object> expectedIngestionView() {
        return orderedMap(
                "endpointId",
                ACTIVE_ID.toString(),
                "configVersion",
                1,
                "status",
                "ACTIVE",
                "sourceType",
                "GENERIC",
                "ingestTokenSha256",
                INGEST_TOKEN_SHA256);
    }

    private static Map<String, Object> expectedDeliveryView() {
        return orderedMap(
                "endpointId",
                ACTIVE_ID.toString(),
                "projectId",
                PROJECT_ID.toString(),
                "name",
                "Active endpoint",
                "configVersion",
                1,
                "status",
                "ACTIVE",
                "destinationUrl",
                "http://localhost:8099/hook");
    }

    private static Map<String, Object> orderedMap(Object... keysAndValues) {
        Map<String, Object> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            map.put((String) keysAndValues[i], keysAndValues[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> entry(String body, UUID endpointId) {
        List<Map<String, Object>> matches = JsonPath.read(body, "$.endpoints[?(@.endpointId == '" + endpointId + "')]");
        assertThat(matches).hasSize(1);
        return matches.getFirst();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo(type);
        assertThat(JsonPath.<Integer>read(response.body(), "$.status")).isEqualTo(status);
        assertThat(JsonPath.<String>read(response.body(), "$.title")).isNotBlank();
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId"))
                .isNotBlank()
                .isEqualTo(response.headers().firstValue("X-Correlation-ID").orElseThrow());
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private HttpResponse<String> get(String path, @Nullable String authorization) throws Exception {
        return send("GET", path, authorization);
    }

    private HttpResponse<String> send(String method, String path, @Nullable String authorization) throws Exception {
        return send(request(method, path, authorization));
    }

    private HttpRequest.Builder request(String method, String path, @Nullable String authorization) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        return request;
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
