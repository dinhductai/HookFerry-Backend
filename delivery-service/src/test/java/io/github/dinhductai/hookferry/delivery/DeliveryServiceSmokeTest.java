package io.github.dinhductai.hookferry.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.delivery.config.ConfigReplicaProperties;
import io.github.dinhductai.hookferry.delivery.config.ManagementClientProperties;
import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatcherProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts the whole application on a random loopback port and calls it over real HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class DeliveryServiceSmokeTest {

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

    @Autowired
    private ManagementClientProperties management;

    @Autowired
    private ConfigReplicaProperties configReplica;

    @Autowired
    private DispatcherProperties dispatcher;

    @Test
    void healthEndpointReportsUpWithCorrelationId() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                .header(CorrelationIdFilter.HEADER, "smoke-test_1")
                .build();

        HttpResponse<String> response;
        try (HttpClient client = HttpClient.newHttpClient()) {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(response.body(), "$.status")).isEqualTo("UP");
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).hasValue("smoke-test_1");
    }

    @Test
    void servesTheApiDocumentWithoutSwaggerUi() throws Exception {
        HttpResponse<String> document = get("/v3/api-docs");

        assertThat(document.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(document.body(), "$.openapi")).startsWith("3.");
        // No Swagger UI: refused outside the API's paths (M1-4), and not found within them.
        for (String ui : List.of("/swagger-ui.html", "/swagger-ui/index.html")) {
            assertThat(get(ui).statusCode()).as(ui).isEqualTo(403);
        }
        assertThat(get("/v3/api-docs/swagger-config").statusCode()).isEqualTo(404);
    }

    @Test
    void usesTheApprovedTimeoutsAndInterval() {
        assertThat(management.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(management.readTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(configReplica.reconcileInterval()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void usesTheApprovedDispatcherSettings() {
        assertThat(dispatcher.workers()).isEqualTo(4);
        assertThat(dispatcher.pollInterval()).isEqualTo(Duration.ofMillis(250));
        assertThat(dispatcher.lease()).isEqualTo(Duration.ofSeconds(60));
        assertThat(dispatcher.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(dispatcher.requestTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(dispatcher.recoveryInterval()).isEqualTo(Duration.ofSeconds(15));
        assertThat(dispatcher.missingDestinationDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(dispatcher.shutdownTimeout()).isEqualTo(Duration.ofSeconds(15));
        assertThat(dispatcher.allowedHosts()).isEmpty();
        // The test profile allows private destinations for the dispatcher tests' WireMock; the service's default is
        // off.
        assertThat(dispatcher.allowPrivateDestinations()).isTrue();
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .header("Authorization", "Bearer " + TestTokens.operatorToken())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
