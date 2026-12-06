package io.github.dinhductai.hookferry.bff.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/** Problem Details and {@code Cache-Control: no-store} over real HTTP, for answers that are not relayed. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ErrorResponsesIntegrationTest {

    @org.springframework.test.context.DynamicPropertySource
    static void keycloak(org.springframework.test.context.DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
    }

    @LocalServerPort
    private int port;

    @Test
    void answersAnUnknownPathWithAProblemThatRepeatsNothingOfIt() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);
        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(
                    browser.apply(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/api/test-only-unknown/path-marker")))
                            .header(CorrelationIdFilter.HEADER, "errors-1")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:not-found");
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo("/");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("errors-1");
        assertThat(response.body()).doesNotContain("path-marker").doesNotContain("test-only-unknown");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/actuator/health", "/error"})
    void marksEveryOtherResponseNoStoreToo(String path) throws Exception {
        HttpResponse<String> response = get(path, "errors-2");

        assertThat(response.headers().firstValue("Cache-Control")).as(path).hasValue("no-store");
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).hasValue("errors-2");
    }

    @Test
    void answersTheErrorPageItselfWithAProblem() throws Exception {
        HttpResponse<String> response = get("/error", "errors-3");

        assertThat(response.statusCode()).isEqualTo(500);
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
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
