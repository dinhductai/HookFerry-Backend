package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The source address behind the edge (TD-22). Only the configured proxy, here 127.0.0.1 as a one-address CIDR block,
 * may set it with {@code X-Forwarded-For}; the edge has a fixed address in Compose. Requests come over a socket, from
 * 127.0.0.1 as the proxy, or from 127.0.0.2 as any other peer.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.tomcat.remoteip.internal-proxies=127.0.0.1/32")
@Testcontainers
class ForwardedAddressIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final String CLIENT = "203.0.113.9";
    private static final String OTHER_CLIENT = "198.51.100.7";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @LocalServerPort
    private int port;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @Test
    void theTrustedProxySetsTheSourceAddressAndTheHeaderIsNotStored() throws Exception {
        // What the edge sends: its own X-Forwarded-For and X-Forwarded-Proto, nothing the client sent under those
        // names.
        Map<String, Object> event =
                accept("127.0.0.1", "X-Forwarded-For: " + CLIENT + "\r\n" + "X-Forwarded-Proto: http\r\n");

        assertThat(event).containsEntry("source_ip", CLIENT);
        assertThat(event.get("headers"))
                .isEqualTo("[[\"Host\", \"localhost\"], [\"X-Forwarded-Proto\", \"http\"],"
                        + " [\"Content-Type\", \"application/json\"], [\"Content-Length\", \"2\"],"
                        + " [\"Connection\", \"close\"]]");
    }

    @Test
    void anyOtherPeerCannotSetTheSourceAddress() throws Exception {
        // 127.0.0.2 is inside the loopback block but not the configured address: the trust is exact, not a subnet.
        Map<String, Object> event = accept("127.0.0.2", "X-Forwarded-For: " + CLIENT + "\r\n");

        assertThat(event).containsEntry("source_ip", "127.0.0.2");
        assertThat((String) event.get("headers")).contains("[\"X-Forwarded-For\", \"" + CLIENT + "\"]");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Forwarded: for=" + OTHER_CLIENT,
                "X-Real-IP: " + OTHER_CLIENT,
                "X-Client-IP: " + OTHER_CLIENT,
                "True-Client-IP: " + OTHER_CLIENT,
                "CF-Connecting-IP: " + OTHER_CLIENT,
                "X-Original-Forwarded-For: " + OTHER_CLIENT
            })
    void noOtherForwardingHeaderSetsTheSourceAddressEvenFromTheTrustedProxy(String header) throws Exception {
        Map<String, Object> event = accept("127.0.0.1", header + "\r\n");

        assertThat(event).containsEntry("source_ip", "127.0.0.1");
        assertThat((String) event.get("headers")).contains(OTHER_CLIENT);
    }

    @Test
    void anAppendedListGivesItsLastAddressAndTheRestIsStoredAsTheHeader() throws Exception {
        // Why the edge replaces the header instead of appending to it: the client's own entries would be stored.
        Map<String, Object> event = accept("127.0.0.1", "X-Forwarded-For: " + OTHER_CLIENT + ", " + CLIENT + "\r\n");

        assertThat(event).containsEntry("source_ip", CLIENT);
        assertThat((String) event.get("headers")).contains("[\"X-Forwarded-For\", \"" + OTHER_CLIENT + "\"]");
    }

    /** Sends a webhook from the given loopback address with the extra header lines and returns the stored event. */
    private Map<String, Object> accept(String from, String extraHeaderLines) throws Exception {
        RawHttp.Response response = RawHttp.exchangeFrom(
                InetAddress.getByName(from),
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\n"
                        + "Host: localhost\r\n"
                        + extraHeaderLines
                        + "Content-Type: application/json\r\n"
                        + "Content-Length: 2\r\n"
                        + "Connection: close\r\n",
                "{}".getBytes(StandardCharsets.UTF_8));

        assertThat(response.status()).isEqualTo(200);
        return IntakeFixtures.event(jdbc, UUID.fromString(JsonPath.read(response.body(), "$.eventId")));
    }
}
