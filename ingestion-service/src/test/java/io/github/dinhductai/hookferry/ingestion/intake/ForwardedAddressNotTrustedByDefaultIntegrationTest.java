package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * With no trusted proxy configured, as in runs on this machine, nobody sets the source address (TD-22). Tomcat's own
 * default would trust loopback and the private ranges, so this request from 127.0.0.1 shows that the empty setting
 * does not fall back to it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ForwardedAddressNotTrustedByDefaultIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @LocalServerPort
    private int port;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @Test
    void theTcpPeerIsStoredAndTheForwardedHeadersAreKeptAsHeaders() throws Exception {
        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + "X-Forwarded-For: 203.0.113.9\r\n"
                        + "X-Forwarded-Proto: https\r\n"
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: 2\r\n"
                        + "Connection: close\r\n",
                "{}".getBytes(StandardCharsets.UTF_8));

        assertThat(response.status()).isEqualTo(200);
        Map<String, Object> event =
                IntakeFixtures.event(jdbc, UUID.fromString(JsonPath.read(response.body(), "$.eventId")));
        assertThat(event).containsEntry("source_ip", "127.0.0.1");
        assertThat((String) event.get("headers"))
                .contains("[\"X-Forwarded-For\", \"203.0.113.9\"]", "[\"X-Forwarded-Proto\", \"https\"]");
    }
}
