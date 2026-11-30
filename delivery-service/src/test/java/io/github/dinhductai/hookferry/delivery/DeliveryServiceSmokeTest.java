package io.github.dinhductai.hookferry.delivery;

import static org.assertj.core.api.Assertions.assertThat;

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

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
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
        for (String ui : List.of("/swagger-ui.html", "/swagger-ui/index.html", "/v3/api-docs/swagger-config")) {
            assertThat(get(ui).statusCode()).as(ui).isEqualTo(404);
        }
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
        assertThat(dispatcher.allowedHosts()).isEqualTo(List.of("localhost"));
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }
}
