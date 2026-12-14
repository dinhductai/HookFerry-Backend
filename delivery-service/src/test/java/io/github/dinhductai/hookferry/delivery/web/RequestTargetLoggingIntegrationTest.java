package io.github.dinhductai.hookferry.delivery.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestTokens;
import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

/**
 * A request's target never reaches the logs, which could keep a secret a client put in a path or query: neither when
 * Spring MVC finds no handler for it, nor when Tomcat refuses it while parsing, before any filter runs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class RequestTargetLoggingIntegrationTest {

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

    private static final String PATH_MARKER = "test-only-secret-path-marker";
    private static final String TARGET_MARKER = "test-only-secret-target-marker";

    @LocalServerPort
    private int port;

    @Test
    void neverLogsOrAnswersWithAnUnknownPath(CapturedOutput output) throws Exception {
        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/api/delivery/" + PATH_MARKER + "/events"))
                            .header(CorrelationIdFilter.HEADER, "target-log-1")
                            .header("Authorization", "Bearer " + TestTokens.operatorToken())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("target-log-1");
        assertThat(response.body()).doesNotContain(PATH_MARKER);
        assertThat(output.getAll()).doesNotContain(PATH_MARKER);
    }

    /** An unencoded '{' in the query: Tomcat answers 400 itself, as documented, and must not log the target. */
    @Test
    void neverLogsAMalformedRequestTargetTomcatRefuses(CapturedOutput output) throws Exception {
        String response;
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/delivery/events?token={" + TARGET_MARKER + "} HTTP/1.1\r\n"
                            + "Host: 127.0.0.1\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = socket.getInputStream();
            response = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
        }

        assertThat(response).startsWith("HTTP/1.1 400");
        assertThat(response).doesNotContain(TARGET_MARKER);
        assertThat(output.getAll()).doesNotContain(TARGET_MARKER);
    }
}
