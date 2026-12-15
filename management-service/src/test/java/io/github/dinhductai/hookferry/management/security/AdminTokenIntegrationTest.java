package io.github.dinhductai.hookferry.management.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.TestTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Which token reaches which API (M1-5): the operator's token, with the realm role {@code hookferry-admin}, reaches the
 * admin API and never the internal one; a service account's token, with the scope {@code config.read}, reaches the
 * internal API and never the admin one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AdminTokenIntegrationTest {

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

    /** No handler exists here, so a caller allowed in gets Spring MVC's 404, and one refused gets 401 or 403. */
    private static final String ADMIN_PATH = "/api/management/test-only-unknown-path";

    private static final String INTERNAL_PATH = "/internal/v1/ingestion/endpoints";

    @LocalServerPort
    int port;

    @Test
    void theOperatorsTokenReachesTheAdminApiOnly() throws Exception {
        String operator = TestTokens.operatorToken();

        assertThat(statusOf(ADMIN_PATH, operator)).isEqualTo(404);
        assertThat(statusOf(INTERNAL_PATH, operator)).isEqualTo(403);
    }

    @Test
    void aServiceAccountsTokenReachesTheInternalApiOnly() throws Exception {
        String service = TestTokens.serviceAccountToken();

        assertThat(statusOf(INTERNAL_PATH, service)).isEqualTo(200);
        assertThat(statusOf(ADMIN_PATH, service)).isEqualTo(403);
    }

    @Test
    void anOperatorWithoutTheRoleIsRefused() throws Exception {
        String roleless = TestTokens.sign(TestTokens.operatorClaims()
                .claim("realm_access", Map.of("roles", List.of("default-roles-hookferry")))
                .build());

        assertThat(statusOf(ADMIN_PATH, roleless)).isEqualTo(403);
    }

    @Test
    void theAdminApiNeedsAToken() throws Exception {
        assertThat(statusOf(ADMIN_PATH, null)).isEqualTo(401);
        assertThat(statusOf("/v3/api-docs", null)).isEqualTo(401);
    }

    private int statusOf(String path, @Nullable String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        }
    }
}
