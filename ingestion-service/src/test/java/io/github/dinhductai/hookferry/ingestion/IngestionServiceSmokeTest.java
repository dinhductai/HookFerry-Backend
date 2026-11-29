package io.github.dinhductai.hookferry.ingestion;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.config.ConfigReplicaProperties;
import io.github.dinhductai.hookferry.ingestion.config.ManagementClientProperties;
import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.ingestion.intake.IntakeProperties;
import io.github.dinhductai.hookferry.ingestion.outbox.OutboxProperties;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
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
class IngestionServiceSmokeTest {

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
    private IntakeProperties intake;

    @Autowired
    private CachingConnectionFactory rabbitConnections;

    @Autowired
    private OutboxProperties outbox;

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
    void usesTheApprovedTimeoutsAndInterval() {
        assertThat(management.connectTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThat(management.readTimeout()).isEqualTo(Duration.ofSeconds(5));
        assertThat(configReplica.reconcileInterval()).isEqualTo(Duration.ofSeconds(60));
    }

    @Test
    void acceptsBodiesUpToOneMebibyteByDefault() {
        assertThat(intake.maxBodyBytes()).isEqualTo(1024 * 1024);
    }

    @Test
    void enablesCorrelatedConfirmsAndReturns() {
        // Correlated confirms; simple ones would not complete each publish's own CorrelationData.
        assertThat(rabbitConnections.isPublisherConfirms()).isTrue();
        assertThat(rabbitConnections.isSimplePublisherConfirms()).isFalse();
        assertThat(rabbitConnections.isPublisherReturns()).isTrue();
    }

    @Test
    void usesTheApprovedRelaySettings() {
        assertThat(outbox.pollInterval()).isEqualTo(Duration.ofMillis(500));
        assertThat(outbox.batchSize()).isEqualTo(50);
        assertThat(outbox.confirmTimeout()).isEqualTo(Duration.ofSeconds(5));
    }
}
