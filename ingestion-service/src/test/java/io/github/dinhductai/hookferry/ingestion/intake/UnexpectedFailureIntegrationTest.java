package io.github.dinhductai.hookferry.ingestion.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * An unexpected failure on the webhook path whose exception messages quote secrets, as a library's might. The intake
 * service, a boundary this service owns, is replaced so that it throws one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class UnexpectedFailureIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final String TOKEN = "test-only-failure-token-0123456789-abcdefghij";
    private static final String[] SECRETS = {
        TOKEN, "test-only-failure-body", "test-only-failure-query", "test-only-failure-header", "test-only-db-value"
    };

    @MockitoBean
    private WebhookIntake intake;

    @LocalServerPort
    private int port;

    @Test
    void logsTheFailureByItsTypesWithoutAnyExceptionMessage(CapturedOutput output) throws Exception {
        when(intake.activeEndpointFor(anyString()))
                .thenThrow(new IllegalStateException(
                        "lookup failed for token " + TOKEN + " and body test-only-failure-body",
                        new IllegalArgumentException(
                                "query test-only-failure-query, header test-only-failure-header",
                                new RuntimeException("duplicate value test-only-db-value"))));

        HttpResponse<String> response;
        try (HttpClient http =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            response = http.send(
                    HttpRequest.newBuilder(URI.create(
                                    "http://127.0.0.1:" + port + "/hooks/" + TOKEN + "?q=test-only-failure-query"))
                            .header("X-Secret", "test-only-failure-header")
                            .POST(HttpRequest.BodyPublishers.ofString("test-only-failure-body"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:internal-server-error");
        assertThat(response.body()).doesNotContain(SECRETS);
        String correlationId = response.headers().firstValue("X-Correlation-ID").orElseThrow();
        assertThat(output)
                .contains(
                        "Request failed",
                        "\"correlationId\":\"" + correlationId + "\"",
                        "java.lang.IllegalStateException",
                        "java.lang.IllegalArgumentException",
                        "java.lang.RuntimeException")
                .doesNotContain(SECRETS);
    }
}
