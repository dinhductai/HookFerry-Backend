package io.github.dinhductai.hookferry.management.internalapi;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.serviceUnavailable;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.TestTokens;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Keycloak's keys cannot be fetched (Keycloak down, nothing cached yet): the token can be neither accepted nor refused. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class KeysUnavailableIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    static final WireMockServer KEYS = new WireMockServer(options().dynamicPort());

    static {
        KEYS.start();
        KEYS.stubFor(get(urlPathEqualTo(TestTokens.JWKS_PATH)).willReturn(serviceUnavailable()));
    }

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
    void answersWithAServerErrorAndNeverWithTheData(CapturedOutput output) throws Exception {
        String token = TestTokens.serviceAccountToken();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/internal/v1/ingestion/endpoints"))
                .header("Authorization", "Bearer " + token)
                .build();

        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:token-keys-unavailable");
        assertThat(response.body()).doesNotContain("endpoints", "127.0.0.1:" + KEYS.port(), "certs");
        assertThat(output).doesNotContain(token, "threw exception").contains("signing keys are unavailable");
    }
}
