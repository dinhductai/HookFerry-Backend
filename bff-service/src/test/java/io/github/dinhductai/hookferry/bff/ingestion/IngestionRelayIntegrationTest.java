package io.github.dinhductai.hookferry.bff.ingestion;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The BFF's route to Ingestion's pending-ingestion status (M1-9), against a WireMock Ingestion. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IngestionRelayIntegrationTest {

    @RegisterExtension
    static final WireMockExtension INGESTION = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void ingestion(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.ingestion.url", INGESTION::baseUrl);
    }

    private static final String STATUS = "/api/ingestion/status";
    private static final String BODY = "{\"pendingCount\":3,\"oldestPendingSince\":\"2026-12-18T15:00:00Z\"}";

    @LocalServerPort
    private int port;

    @BeforeEach
    void ingestion() {
        INGESTION.stubFor(any(anyUrl())
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(BODY)));
    }

    @Test
    void relaysTheStatusWithTheSessionsTokenAndWithoutTheQuery() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response =
                send(browser.apply(request(STATUS + "?x=1")).GET());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(BODY);
        assertThat(INGESTION.getAllServeEvents()).hasSize(1);
        LoggedRequest relayed = INGESTION.getAllServeEvents().getFirst().getRequest();
        assertThat(relayed.getMethod().getName()).isEqualTo("GET");
        assertThat(relayed.getUrl()).isEqualTo(STATUS);
        assertThat(relayed.getHeader("Authorization")).isEqualTo("Bearer " + TestKeycloak.ACCESS_TOKEN);
        assertThat(relayed.containsHeader("Cookie")).isFalse();
    }

    @Test
    void anotherMethodNeverReachesIngestion() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response =
                send(browser.apply(request(STATUS)).method("PUT", HttpRequest.BodyPublishers.noBody()));

        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(INGESTION.getAllServeEvents()).isEmpty();
    }

    @Test
    void needsTheAdminRole() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, 300, List.of("default-roles-hookferry"));

        assertThat(send(browser.apply(request(STATUS))).statusCode()).isEqualTo(403);
        assertThat(INGESTION.getAllServeEvents()).isEmpty();
    }

    @Test
    void needsASession() throws Exception {
        assertThat(send(request(STATUS)).statusCode()).isEqualTo(401);
        assertThat(INGESTION.getAllServeEvents()).isEmpty();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }
}
