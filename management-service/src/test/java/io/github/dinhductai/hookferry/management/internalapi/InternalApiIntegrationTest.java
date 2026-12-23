package io.github.dinhductai.hookferry.management.internalapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.TestTokens;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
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
 * The internal API and its security over real HTTP, against a real PostgreSQL, with service-account tokens signed by
 * the test and the realm's keys served by WireMock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class InternalApiIntegrationTest {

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

    /** Ingestion's service-account token, with the scope config.read. */
    private final String token = TestTokens.serviceAccountToken();

    @Autowired
    JdbcClient jdbc;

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
                LeakCheck.ACTIVE_DESTINATION));
        endpoints.upsert(new EndpointSettings(
                DELETED_ID,
                PROJECT_ID,
                "Deleted endpoint",
                SourceType.GENERIC,
                EndpointStatus.DELETED,
                "test-only-other-ingest-token",
                LeakCheck.DELETED_DESTINATION));
    }

    @Test
    void ingestionViewListsEveryEndpointWithOnlyTheHashOfItsToken() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST, bearer(token));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(JsonPath.<List<String>>read(response.body(), "$.endpoints[*].endpointId"))
                .contains(ACTIVE_ID.toString(), DELETED_ID.toString());
        assertThat(entry(response.body(), ACTIVE_ID)).containsExactlyEntriesOf(expectedIngestionView());
        LeakCheck.assertLeaksNothing(response.body(), INGEST_TOKEN, "test-only-other-ingest-token", "destinationUrl");
    }

    @Test
    void ingestionViewOfOneEndpoint() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST + "/" + ACTIVE_ID, bearer(token));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
                .containsExactlyEntriesOf(expectedIngestionView());
    }

    @Test
    void deliveryViewListsEveryEndpointWithItsDestinationAndNothingOfItsToken() throws Exception {
        HttpResponse<String> response = get(DELIVERY_LIST, bearer(token));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(response.body(), "$.endpoints[*].status"))
                .contains("ACTIVE", "DELETED");
        assertThat(entry(response.body(), ACTIVE_ID)).containsExactlyEntriesOf(expectedDeliveryView());
        assertThat(response.body()).doesNotContain("ingestToken", INGEST_TOKEN, INGEST_TOKEN_SHA256);
    }

    @ParameterizedTest
    @ValueSource(strings = {INGESTION_LIST, DELIVERY_LIST})
    void listsCarryTheDatabasesConfigurationEpoch(String list) throws Exception {
        HttpResponse<String> response = get(list, bearer(token));

        assertThat(JsonPath.<String>read(response.body(), "$.configurationEpoch"))
                .isEqualTo(configurationEpoch());
        assertThat(JsonPath.<List<String>>read(response.body(), "$.endpoints[*].configurationEpoch"))
                .containsOnly(configurationEpoch());
    }

    @Test
    void deliveryViewOfOneEndpoint() throws Exception {
        HttpResponse<String> response = get(DELIVERY_LIST + "/" + ACTIVE_ID, bearer(token));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
                .containsExactlyEntriesOf(expectedDeliveryView());
    }

    @ParameterizedTest
    @ValueSource(strings = {INGESTION_LIST, DELIVERY_LIST})
    void answersAnUnknownEndpointIdWith404(String list) throws Exception {
        HttpResponse<String> response = get(list + "/" + UUID.randomUUID(), bearer(token));

        assertProblem(response, 404, "urn:hookferry:problem:endpoint-not-found");
        assertThat(JsonPath.<String>read(response.body(), "$.detail")).isEqualTo("No endpoint has this ID.");
    }

    @ParameterizedTest
    @ValueSource(strings = {INGESTION_LIST, DELIVERY_LIST})
    void answersAMalformedEndpointIdWith400(String list) throws Exception {
        HttpResponse<String> response = get(list + "/not-a-uuid", bearer(token));

        assertProblem(response, 400, "urn:hookferry:problem:bad-request");
    }

    static Stream<Arguments> requestsWithoutAValidToken() throws Exception {
        String token = TestTokens.serviceAccountToken();
        Instant now = Instant.now();
        String realmKeyId = TestTokens.REALM_KEY.getKeyID();
        List<@Nullable String> authorizations = new ArrayList<>(List.of(
                "Bearer wrong",
                // The shared token that came before M1-4.
                "Bearer test-only-internal-token-not-a-secret-0123456789",
                "Bearer " + token + "x",
                "Bearer " + token.substring(1),
                "Bearer  " + token,
                "Basic " + Base64.getEncoder().encodeToString(("internal:" + token).getBytes()),
                token,
                bearer(TestTokens.sign(TestTokens.serviceAccountClaims()
                        .issuer("http://evil.test/auth/realms/hookferry")
                        .build())),
                bearer(TestTokens.sign(TestTokens.serviceAccountClaims()
                        .audience("hookferry-delivery")
                        .build())),
                bearer(TestTokens.sign(TestTokens.serviceAccountClaims()
                        .expirationTime(Date.from(now.minusSeconds(60)))
                        .build())),
                bearer(TestTokens.sign(TestTokens.serviceAccountClaims()
                        .notBeforeTime(Date.from(now.plusSeconds(60)))
                        .build())),
                // Signed with a key the realm does not publish, under its own key ID and under the realm's.
                bearer(TestTokens.sign(TestTokens.serviceAccountClaims().build(), TestTokens.OTHER_KEY)),
                bearer(TestTokens.sign(
                        TestTokens.serviceAccountClaims().build(), realmKeyId, new RSASSASigner(TestTokens.OTHER_KEY))),
                bearer(new PlainJWT(TestTokens.serviceAccountClaims().build()).serialize()),
                bearer(TestTokens.sign(
                        TestTokens.serviceAccountClaims().build(),
                        realmKeyId,
                        new MACSigner("test-only-hmac-secret-0123456789abcdef".getBytes())))));
        authorizations.add(null);
        List<String> paths = List.of(
                INGESTION_LIST, INGESTION_LIST + "/" + ACTIVE_ID, DELIVERY_LIST, DELIVERY_LIST + "/" + ACTIVE_ID);
        return paths.stream()
                .flatMap(path -> authorizations.stream().map(authorization -> Arguments.of(path, authorization)));
    }

    @ParameterizedTest
    @MethodSource("requestsWithoutAValidToken")
    void answersTheInternalApiWith401WithoutAValidToken(String path, @Nullable String authorization) throws Exception {
        HttpResponse<String> response = get(path, authorization);

        assertProblem(response, 401, "urn:hookferry:problem:unauthenticated");
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(JsonPath.<String>read(response.body(), "$.detail"))
                .isEqualTo("A valid service-account token is required.");
        LeakCheck.assertLeaksNothing(response.body(), "endpoints");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "profile email", "config.write", "config.reader"})
    void answersAValidTokenWithoutTheScopeConfigReadWith403(String scope) throws Exception {
        String withoutScope = TestTokens.sign(
                TestTokens.serviceAccountClaims().claim("scope", scope).build());

        HttpResponse<String> response = get(INGESTION_LIST, bearer(withoutScope));

        assertProblem(response, 403, "urn:hookferry:problem:forbidden");
        LeakCheck.assertLeaksNothing(response.body(), "endpoints");
    }

    @Test
    void acceptsATokenThatExpiredWithinTheClockSkew() throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet justExpired = TestTokens.serviceAccountClaims()
                .issueTime(Date.from(now.minusSeconds(310)))
                .expirationTime(Date.from(now.minusSeconds(10)))
                .build();

        HttpResponse<String> response = get(INGESTION_LIST, bearer(TestTokens.sign(justExpired)));

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void acceptsAnAudienceListThatContainsManagement() throws Exception {
        JWTClaimsSet twoAudiences = TestTokens.serviceAccountClaims()
                .audience(List.of("account", "hookferry-management"))
                .build();

        HttpResponse<String> response = get(DELIVERY_LIST, bearer(TestTokens.sign(twoAudiences)));

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/html", "application/xml"})
    void refusesWithoutTheTokenWhateverTheClientAccepts(String accept) throws Exception {
        HttpResponse<String> withoutToken =
                send(request("GET", INGESTION_LIST, null).header("Accept", accept));
        HttpResponse<String> deniedPath =
                send(request("GET", "/actuator/env", bearer(token)).header("Accept", accept));

        assertThat(withoutToken.statusCode()).isEqualTo(401);
        assertThat(deniedPath.statusCode()).isEqualTo(403);
        assertThat(withoutToken.body()).doesNotContain("endpoints");
    }

    @Test
    void acceptsTheSchemeNameInAnyCase() throws Exception {
        HttpResponse<String> response = get(INGESTION_LIST, "bearer " + token);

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
        HttpResponse<String> withToken = send(method, path, bearer(token));

        assertProblem(withoutToken, 401, "urn:hookferry:problem:unauthenticated");
        assertProblem(withToken, 403, "urn:hookferry:problem:forbidden");
    }

    /**
     * Spring Security 7 serves the resource server's metadata (RFC 9728) to anyone, and offers no switch to turn it
     * off. It names only this service's own address, as the request reached it, and the Bearer header.
     */
    @Test
    void servesOnlyTheResourceServersOwnMetadataWithoutAToken() throws Exception {
        HttpResponse<String> response = get("/.well-known/oauth-protected-resource", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(response.body(), "$"))
                .containsOnlyKeys("resource", "bearer_methods_supported", "tls_client_certificate_bound_access_tokens")
                .containsEntry("resource", "http://127.0.0.1:" + port)
                .containsEntry("bearer_methods_supported", List.of("header"));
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
        HttpResponse<String> authenticated = get(INGESTION_LIST, bearer(token));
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
        HttpRequest.Builder request = request("GET", path, bearer(token));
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
        String expired = TestTokens.sign(TestTokens.serviceAccountClaims()
                .expirationTime(Date.from(Instant.now().minusSeconds(60)))
                .build());
        get(INGESTION_LIST, bearer(token));
        get(INGESTION_LIST, bearer("test-only-wrong-token-0123456789abcdef0123456789"));
        get(INGESTION_LIST, bearer(expired));
        get(DELIVERY_LIST + "/" + UUID.randomUUID(), bearer(token));

        LeakCheck.assertLeaksNothing(
                output, token, expired, "test-only-wrong-token", INGEST_TOKEN, INGEST_TOKEN_SHA256);
        assertThat(POSTGRES.getLogs()).doesNotContain(token, INGEST_TOKEN);
    }

    private Map<String, Object> expectedIngestionView() {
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
                INGEST_TOKEN_SHA256,
                "configurationEpoch",
                configurationEpoch());
    }

    private Map<String, Object> expectedDeliveryView() {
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
                LeakCheck.ACTIVE_DESTINATION,
                "maxAttempts",
                7,
                "timeoutSeconds",
                10,
                "maxConcurrentAttempts",
                5,
                "configurationEpoch",
                configurationEpoch());
    }

    /** The epoch the migration created with this database. */
    private String configurationEpoch() {
        return jdbc.sql("select epoch::text from configuration_epoch")
                .query(String.class)
                .single();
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
