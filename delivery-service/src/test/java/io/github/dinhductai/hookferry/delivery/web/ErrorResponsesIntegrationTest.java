package io.github.dinhductai.hookferry.delivery.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestTokens;
import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Problem Details and {@code Cache-Control: no-store} over real HTTP, for answers outside the query API. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ErrorResponsesIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    static final WireMockServer KEYS = TestTokens.startKeyServer();

    @AfterAll
    static void stopKeys() {
        KEYS.stop();
    }

    @DynamicPropertySource
    static void dataSourceAndKeys(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestTokens.register(KEYS, registry);
    }

    @LocalServerPort
    private int port;

    @Test
    void answersAnUnknownPathWithAProblemThatRepeatsNothingOfIt() throws Exception {
        HttpResponse<String> response = get("/api/delivery/test-only-unknown/path-marker", "errors-1");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:not-found");
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo("/");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("errors-1");
        assertThat(response.body()).doesNotContain("path-marker").doesNotContain("test-only-unknown");
    }

    /** Outside the API's paths no token opens anything (M1-4): a refusal, which repeats nothing of the path either. */
    @Test
    void refusesAPathOutsideTheApiEvenWithAToken() throws Exception {
        HttpResponse<String> response = get("/test-only-unknown/path-marker", "errors-5");

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:forbidden");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("errors-5");
        assertThat(response.body()).doesNotContain("path-marker").doesNotContain("test-only-unknown");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/v3/api-docs", "/error"})
    void marksEveryOtherResponseNoStoreToo(String path) throws Exception {
        HttpResponse<String> response = get(path, "errors-2");

        assertThat(response.headers().firstValue("Cache-Control")).as(path).hasValue("no-store");
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).hasValue("errors-2");
    }

    @Test
    void answersTheErrorPageItselfWithAProblem() throws Exception {
        HttpResponse<String> response = get("/error", "errors-3");

        // Only the container's own forwards reach the error page (M1-4): a request for it is refused like any path.
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("errors-3");
    }

    /**
     * Tomcat refuses an encoded slash or NUL in the path while parsing the request, before any filter or error page:
     * its own HTML 400, without {@code no-store} or a correlation ID, and without the path.
     */
    @Test
    void leavesRequestsTomcatRefusesBeforeAnyFilterToTomcat() throws Exception {
        for (String path : List.of("/api/delivery/events/%2F", "/api/delivery/events/%00")) {
            HttpResponse<String> response = get(path, "errors-4");

            assertThat(response.statusCode()).as(path).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type")).hasValue("text/html;charset=utf-8");
            assertThat(response.headers().firstValue("Cache-Control")).isEmpty();
            assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER))
                    .isEmpty();
            assertThat(response.body()).doesNotContain("delivery").doesNotContain("%2F");
        }
    }

    private HttpResponse<String> get(String path, String correlationId) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .header(CorrelationIdFilter.HEADER, correlationId)
                            .header("Authorization", "Bearer " + TestTokens.operatorToken())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
