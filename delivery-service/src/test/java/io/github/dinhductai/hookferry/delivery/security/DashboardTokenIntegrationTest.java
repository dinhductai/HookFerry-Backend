package io.github.dinhductai.hookferry.delivery.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The query API's token checks (M1-4): only the operator's token with the role hookferry-admin reads it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DashboardTokenIntegrationTest {

    private static final String EVENTS = "/api/delivery/events";
    private static final String EVENT = EVENTS + "/5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51";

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

    @Test
    void servesMetricsWithoutATokenForPrometheus() throws Exception {
        HttpResponse<String> response = get("/actuator/prometheus", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("jvm_memory_used_bytes");
    }

    @ParameterizedTest
    @ValueSource(strings = {EVENTS, EVENT, "/v3/api-docs", "/v3/api-docs.yaml"})
    void answersTheOperatorsToken(String path) throws Exception {
        HttpResponse<String> response = get(path, bearer(TestTokens.operatorToken()));

        assertThat(response.statusCode()).as(response.body()).isIn(200, 404);
        if (path.equals(EVENT)) {
            assertThat(JsonPath.<String>read(response.body(), "$.type"))
                    .isEqualTo("urn:hookferry:problem:event-not-found");
        }
    }

    static Stream<Arguments> requestsWithoutAValidToken() throws Exception {
        String token = TestTokens.operatorToken();
        Instant now = Instant.now();
        String realmKeyId = TestTokens.REALM_KEY.getKeyID();
        List<@Nullable String> authorizations = new ArrayList<>(List.of(
                "Bearer wrong",
                "Bearer " + token + "x",
                "Bearer " + token.substring(1),
                token,
                // A service account's token names Management, never Delivery.
                bearer(TestTokens.serviceAccountToken()),
                bearer(TestTokens.sign(TestTokens.operatorClaims()
                        .issuer("http://evil.test/auth/realms/hookferry")
                        .build())),
                bearer(TestTokens.sign(TestTokens.operatorClaims()
                        .audience(List.of("hookferry-management", "account"))
                        .build())),
                bearer(TestTokens.sign(TestTokens.operatorClaims()
                        .expirationTime(Date.from(now.minusSeconds(60)))
                        .build())),
                bearer(TestTokens.sign(TestTokens.operatorClaims()
                        .notBeforeTime(Date.from(now.plusSeconds(60)))
                        .build())),
                // Signed with a key the realm does not publish, under its own key ID and under the realm's.
                bearer(TestTokens.sign(TestTokens.operatorClaims().build(), TestTokens.OTHER_KEY)),
                bearer(TestTokens.sign(
                        TestTokens.operatorClaims().build(), realmKeyId, new RSASSASigner(TestTokens.OTHER_KEY))),
                bearer(new PlainJWT(TestTokens.operatorClaims().build()).serialize()),
                bearer(TestTokens.sign(
                        TestTokens.operatorClaims().build(),
                        realmKeyId,
                        new MACSigner("test-only-hmac-secret-0123456789abcdef".getBytes())))));
        authorizations.add(null);
        return Stream.of(EVENTS, EVENT, "/v3/api-docs")
                .flatMap(path -> authorizations.stream().map(authorization -> Arguments.of(path, authorization)));
    }

    @ParameterizedTest
    @MethodSource("requestsWithoutAValidToken")
    void answers401WithoutAValidToken(String path, @Nullable String authorization) throws Exception {
        HttpResponse<String> response = get(path, authorization);

        assertProblem(response, 401, "urn:hookferry:problem:unauthenticated");
        assertThat(response.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
        assertThat(JsonPath.<String>read(response.body(), "$.detail"))
                .isEqualTo("A valid dashboard token is required.");
        assertThat(response.body()).doesNotContain("events\"").doesNotContain("openapi");
    }

    @ParameterizedTest
    @CsvSource(
            value = {"'[]'", "'[\"hookferry-viewer\"]'", "'[\"HOOKFERRY-ADMIN\"]'", "'[\"ROLE_hookferry-admin\"]'"},
            quoteCharacter = '\'')
    void answers403ToAValidTokenWithoutTheRole(String roles) throws Exception {
        List<String> names = JsonPath.read(roles, "$");
        String withoutRole = TestTokens.sign(TestTokens.operatorClaims()
                .claim("realm_access", Map.of("roles", names))
                .build());

        HttpResponse<String> response = get(EVENTS, bearer(withoutRole));

        assertProblem(response, 403, "urn:hookferry:problem:forbidden");
        assertThat(response.body()).doesNotContain("events\"");
    }

    /** The reveal (M1-7) has the event detail's rule: a token without the role reveals nothing and logs no reveal. */
    @Test
    void refusesTheRevealWithoutATokenOrWithoutTheRole(CapturedOutput output) throws Exception {
        String reveal = EVENTS + "/" + UUID.randomUUID() + "/reveal";
        String withoutRole = TestTokens.sign(TestTokens.operatorClaims()
                .claim("realm_access", Map.of("roles", List.of("hookferry-viewer")))
                .build());

        assertProblem(send("POST", reveal, null), 401, "urn:hookferry:problem:unauthenticated");
        assertProblem(send("POST", reveal, bearer(withoutRole)), 403, "urn:hookferry:problem:forbidden");
        assertThat(output.getOut()).doesNotContain("Masked values revealed");
    }

    @Test
    void answers403ToATokenWithoutRealmRoles() throws Exception {
        JWTClaimsSet noRoles =
                TestTokens.operatorClaims().claim("realm_access", null).build();

        HttpResponse<String> response = get(EVENTS, bearer(TestTokens.sign(noRoles)));

        assertProblem(response, 403, "urn:hookferry:problem:forbidden");
    }

    @Test
    void acceptsATokenThatExpiredWithinTheClockSkew() throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet justExpired = TestTokens.operatorClaims()
                .issueTime(Date.from(now.minusSeconds(310)))
                .expirationTime(Date.from(now.minusSeconds(10)))
                .build();

        HttpResponse<String> response = get(EVENTS, bearer(TestTokens.sign(justExpired)));

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void acceptsTheAudienceAsASingleValue() throws Exception {
        JWTClaimsSet oneAudience =
                TestTokens.operatorClaims().audience("hookferry-delivery").build();

        HttpResponse<String> response = get(EVENTS, bearer(TestTokens.sign(oneAudience)));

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
        "GET, /internal/v1/delivery/endpoints",
        "GET, /swagger-ui.html"
    })
    void deniesEveryPathWithoutARule(String method, String path) throws Exception {
        HttpResponse<String> withoutToken = send(method, path, null);
        HttpResponse<String> withToken = send(method, path, bearer(TestTokens.operatorToken()));

        assertProblem(withoutToken, 401, "urn:hookferry:problem:unauthenticated");
        assertProblem(withToken, 403, "urn:hookferry:problem:forbidden");
    }

    /** Within the API's paths the operator gets Spring MVC's own answers; anyone else, the refusal only. */
    @Test
    void answersAnotherMethodOnTheApiOnlyToTheOperator() throws Exception {
        HttpResponse<String> withoutToken = send("POST", EVENTS, null);
        HttpResponse<String> withToken = send("POST", EVENTS, bearer(TestTokens.operatorToken()));

        assertProblem(withoutToken, 401, "urn:hookferry:problem:unauthenticated");
        assertProblem(withToken, 405, "urn:hookferry:problem:method-not-allowed");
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
        assertThat(get(path, null).statusCode()).isEqualTo(200);
    }

    @Test
    void neverLogsAToken(CapturedOutput output) throws Exception {
        String operator = TestTokens.operatorToken();
        String expired = TestTokens.sign(TestTokens.operatorClaims()
                .expirationTime(Date.from(Instant.now().minusSeconds(60)))
                .build());

        get(EVENTS, bearer(operator));
        get(EVENTS, bearer(expired));

        assertThat(output.getAll()).doesNotContain(operator).doesNotContain(expired);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo(type);
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    private HttpResponse<String> get(String path, @Nullable String authorization) throws Exception {
        return send("GET", path, authorization);
    }

    private HttpResponse<String> send(String method, String path, @Nullable String authorization) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
