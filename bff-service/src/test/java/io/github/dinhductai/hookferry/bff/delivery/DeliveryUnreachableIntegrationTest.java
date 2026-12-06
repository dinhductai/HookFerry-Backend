package io.github.dinhductai.hookferry.bff.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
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

/**
 * Delivery at the discard port (src/test/resources/config/application.yaml), where nothing listens: the connection is
 * refused. The connect timeout is longer than the default here, because Windows takes about two seconds to report a
 * refused connection to a loopback port, which would otherwise be a 504.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "hookferry.delivery.connect-timeout=10s")
@ExtendWith(OutputCaptureExtension.class)
class DeliveryUnreachableIntegrationTest {

    @org.springframework.test.context.DynamicPropertySource
    static void keycloak(org.springframework.test.context.DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
    }

    @LocalServerPort
    private int port;

    @Test
    void answers502WhenDeliveryRefusesTheConnection(CapturedOutput output) throws Exception {
        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(
                    TestKeycloak.browser(port)
                            .apply(HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/api/delivery/events?limit=5")))
                            .header(CorrelationIdFilter.HEADER, "unreachable-1")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:upstream-unavailable");
        assertThat(JsonPath.<String>read(response.body(), "$.detail"))
                .isEqualTo("Delivery could not be reached. Try again later.");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("unreachable-1");
        assertThat(response.body()).doesNotContain("127.0.0.1:9").doesNotContain("limit");
        assertThat(output.getOut())
                .contains("\"outcome\":\"unavailable\"")
                .contains("\"errorType\":\"java.net.ConnectException\"")
                .doesNotContain("127.0.0.1:9")
                .doesNotContain("limit=5");
    }
}
