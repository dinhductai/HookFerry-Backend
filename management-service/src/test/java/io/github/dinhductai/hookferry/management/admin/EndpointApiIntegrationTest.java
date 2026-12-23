package io.github.dinhductai.hookferry.management.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.TestTokens;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The admin API's endpoints over real HTTP, with the operator's token, against a real PostgreSQL (M1-5). */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "hookferry.admin.allowed-destination-hosts=localhost,test-destination")
@Testcontainers
class EndpointApiIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    static final WireMockServer KEYS = TestTokens.startKeyServer();

    @DynamicPropertySource
    static void dataSourceAndKeys(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        TestTokens.register(KEYS, registry);
    }

    @AfterAll
    static void stopKeys() {
        KEYS.stop();
    }

    private static final String DESTINATION = "http://test-destination:8080/orders?key=test-only-secret";

    @LocalServerPort
    int port;

    @Autowired
    EndpointRepository endpoints;

    @Autowired
    JdbcClient jdbc;

    private String projectId;

    private AdminApi api() {
        return new AdminApi(port);
    }

    @BeforeEach
    void createProject() throws Exception {
        projectId = JsonPath.read(
                api().send("POST", "/api/management/projects", null, "{\"name\":\"Shop\"}")
                        .body(),
                "$.id");
    }

    @Test
    void createsAnActiveEndpointWithANewToken() throws Exception {
        AdminApi.Answer created = create("Orders", DESTINATION);

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.header("ETag")).isEqualTo("\"1\"");
        String id = JsonPath.read(created.body(), "$.id");
        assertThat(created.header("Location")).isEqualTo("/api/management/endpoints/" + id);
        assertThat((String) JsonPath.read(created.body(), "$.status")).isEqualTo("ACTIVE");
        assertThat((String) JsonPath.read(created.body(), "$.sourceType")).isEqualTo("GENERIC");
        assertThat((String) JsonPath.read(created.body(), "$.destinationHost")).isEqualTo("test-destination:8080");
        assertThat((String) JsonPath.read(created.body(), "$.destination")).isEqualTo("http://test-destination:8080/…");
        assertThat(created.body()).as("write-only").doesNotContain("destinationUrl", "/orders", "test-only-secret");
        assertThat((String) JsonPath.read(created.body(), "$.ingestToken")).matches("[A-Za-z0-9_-]{43}");

        List<String> listed = JsonPath.read(
                api().send("GET", "/api/management/projects/" + projectId + "/endpoints", null, null)
                        .body(),
                "$.endpoints[*].id");
        assertThat(listed).containsExactly(id);
    }

    @Test
    void editsTheNameAndDestinationFromTheCurrentVersion() throws Exception {
        String path = "/api/management/endpoints/" + idOf(create("Orders", DESTINATION));

        AdminApi.Answer renamed = api().send("PATCH", path, "\"1\"", "{\"name\":\"Payments\"}");
        assertThat(renamed.status()).isEqualTo(200);
        assertThat(renamed.header("ETag")).isEqualTo("\"2\"");
        assertThat((String) JsonPath.read(renamed.body(), "$.destination")).isEqualTo("http://test-destination:8080/…");

        AdminApi.Answer moved =
                api().send("PATCH", path, "\"2\"", "{\"destinationUrl\":\"https://localhost:8443/payments\"}");
        assertThat(moved.status()).isEqualTo(200);
        assertThat((String) JsonPath.read(moved.body(), "$.name")).isEqualTo("Payments");
        assertThat((String) JsonPath.read(moved.body(), "$.destinationHost")).isEqualTo("localhost:8443");
        assertThat((String) JsonPath.read(moved.body(), "$.destination")).isEqualTo("https://localhost:8443/…");
        assertThat(moved.body()).as("a PATCH is never echoed back").doesNotContain("/payments");
        AdminApi.Answer read = api().send("GET", path, null, null);
        assertThat(read.body()).doesNotContain("destinationUrl", "/payments");

        assertThat(api().send("PATCH", path, "\"2\"", "{\"name\":\"Stale\"}").status())
                .isEqualTo(412);
        assertThat(api().send("PATCH", path, null, "{\"name\":\"Blind\"}").status())
                .isEqualTo(428);
    }

    @Test
    void setsTheDeliverySettingsAndKeepsThemThroughOtherChanges() throws Exception {
        AdminApi.Answer created = create("Orders", DESTINATION);
        String path = "/api/management/endpoints/" + idOf(created);
        assertThat(deliverySettings(created)).as("defaults").containsExactly(7, 10, 5);

        AdminApi.Answer edited = api().send(
                        "PATCH",
                        path,
                        "\"1\"",
                        "{\"maxAttempts\":1,\"timeoutSeconds\":30,\"maxConcurrentAttempts\":16}");
        assertThat(edited.status()).isEqualTo(200);
        assertThat(edited.header("ETag")).isEqualTo("\"2\"");
        assertThat(deliverySettings(edited)).containsExactly(1, 30, 16);

        api().send("PATCH", path, "\"2\"", "{\"timeoutSeconds\":5}");
        api().send("POST", path + "/rotate-token", "\"3\"", null);
        AdminApi.Answer disabled = api().send("POST", path + "/disable", "\"4\"", null);
        assertThat(disabled.status()).isEqualTo(200);
        assertThat(deliverySettings(disabled)).containsExactly(1, 5, 16);
        assertThat(deliverySettings(api().send("GET", path, null, null))).containsExactly(1, 5, 16);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"maxAttempts\":0",
                "\"maxAttempts\":21",
                "\"timeoutSeconds\":0",
                "\"timeoutSeconds\":31",
                "\"maxConcurrentAttempts\":0",
                "\"maxConcurrentAttempts\":17"
            })
    void refusesADeliverySettingOutOfRange(String setting) throws Exception {
        String path = "/api/management/endpoints/" + idOf(create("Orders", DESTINATION));

        AdminApi.Answer edit = api().send("PATCH", path, "\"1\"", "{" + setting + "}");
        AdminApi.Answer create = api().send(
                        "POST",
                        "/api/management/projects/" + projectId + "/endpoints",
                        null,
                        "{\"name\":\"Orders\",\"destinationUrl\":\"" + DESTINATION + "\"," + setting + "}");

        for (AdminApi.Answer answer : List.of(edit, create)) {
            assertThat(answer.status()).isEqualTo(400);
            assertThat(answer.problemType()).isEqualTo("urn:hookferry:problem:invalid-request");
            assertThat(answer.body()).contains(setting.substring(1, setting.indexOf(':') - 1) + " must be from 1 to");
        }
    }

    private static List<Integer> deliverySettings(AdminApi.Answer answer) {
        return List.of(
                JsonPath.<Integer>read(answer.body(), "$.maxAttempts"),
                JsonPath.<Integer>read(answer.body(), "$.timeoutSeconds"),
                JsonPath.<Integer>read(answer.body(), "$.maxConcurrentAttempts"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "ftp://localhost/orders",
                "localhost/orders",
                "http://user:password@localhost/orders",
                "http://elsewhere.example/orders",
                "http://localhost:0/orders",
                "http://local host/orders"
            })
    void refusesADestinationThatBreaksARule(String destination) throws Exception {
        AdminApi.Answer answer = create("Orders", destination);

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.problemType()).isEqualTo("urn:hookferry:problem:invalid-request");
        assertThat(answer.body()).doesNotContain(destination);
    }

    @Test
    void refusesADestinationOverTwoThousandFortyEightCharacters() throws Exception {
        String base = "http://localhost/";
        String atTheLimit = base + "a".repeat(Destinations.MAX_LENGTH - base.length());

        assertThat(create("At the limit", atTheLimit).status()).isEqualTo(201);
        assertThat(create("Over it", atTheLimit + "a").status()).isEqualTo(400);
    }

    @Test
    void disablesAndEnablesAnEndpoint() throws Exception {
        String path = "/api/management/endpoints/" + idOf(create("Orders", DESTINATION));

        AdminApi.Answer disabled = api().send("POST", path + "/disable", "\"1\"", null);
        assertThat(disabled.status()).isEqualTo(200);
        assertThat((String) JsonPath.read(disabled.body(), "$.status")).isEqualTo("DISABLED");

        AdminApi.Answer enabled = api().send("POST", path + "/enable", "\"2\"", null);
        assertThat((String) JsonPath.read(enabled.body(), "$.status")).isEqualTo("ACTIVE");
        assertThat(enabled.header("ETag")).isEqualTo("\"3\"");
    }

    @Test
    void rotatesTheTokenToANewOne() throws Exception {
        AdminApi.Answer created = create("Orders", DESTINATION);
        String before = JsonPath.read(created.body(), "$.ingestToken");
        String path = "/api/management/endpoints/" + idOf(created);

        AdminApi.Answer rotated = api().send("POST", path + "/rotate-token", "\"1\"", null);

        assertThat(rotated.status()).isEqualTo(200);
        String after = JsonPath.read(rotated.body(), "$.ingestToken");
        assertThat(after).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(before);
        assertThat(rotated.header("ETag")).isEqualTo("\"2\"");
    }

    @Test
    void deletingKeepsATombstoneThatTheApiNoLongerShows() throws Exception {
        String id = idOf(create("Orders", DESTINATION));
        String path = "/api/management/endpoints/" + id;

        assertThat(api().send("DELETE", path, "\"1\"", null).status()).isEqualTo(204);

        assertThat(api().send("GET", path, null, null).problemType())
                .isEqualTo("urn:hookferry:problem:endpoint-not-found");
        assertThat(api().send("POST", path + "/enable", "\"2\"", null).status()).isEqualTo(404);
        List<String> listed = JsonPath.read(
                api().send("GET", "/api/management/projects/" + projectId + "/endpoints", null, null)
                        .body(),
                "$.endpoints[*].id");
        assertThat(listed).isEmpty();
        assertThat(endpoints.findById(UUID.fromString(id))).hasValueSatisfying(endpoint -> {
            assertThat(endpoint.status()).isEqualTo(EndpointStatus.DELETED);
            assertThat(endpoint.configVersion()).isEqualTo(2);
        });
    }

    @Test
    void everyChangeRecordsANotificationWithTheNewVersion() throws Exception {
        String id = idOf(create("Orders", DESTINATION));
        String path = "/api/management/endpoints/" + id;
        api().send("POST", path + "/disable", "\"1\"", null);
        api().send("POST", path + "/rotate-token", "\"2\"", null);
        api().send("DELETE", path, "\"3\"", null);

        List<String> notifications = jdbc.sql("""
                        select config_version || ' ' || (correlation_id <> '') || ' ' || (last_error is null)
                        from change_outbox where endpoint_id = :id order by config_version
                        """)
                .param("id", UUID.fromString(id))
                .query(String.class)
                .list();

        assertThat(notifications).containsExactly("1 true true", "2 true true", "3 true true", "4 true true");
    }

    @Test
    void aRefusedChangeRecordsNoNotification() throws Exception {
        String id = idOf(create("Orders", DESTINATION));

        api().send("PATCH", "/api/management/endpoints/" + id, "\"1\"", "{\"destinationUrl\":\"ftp://localhost/\"}");
        api().send("POST", "/api/management/endpoints/" + id + "/disable", "\"7\"", null);

        assertThat(jdbc.sql("select count(*) from change_outbox where endpoint_id = :id")
                        .param("id", UUID.fromString(id))
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
    }

    @Test
    void anEndpointNeedsALiveProject() throws Exception {
        String unknown = "/api/management/projects/" + UUID.randomUUID() + "/endpoints";

        assertThat(api().send("GET", unknown, null, null).problemType())
                .isEqualTo("urn:hookferry:problem:project-not-found");
        assertThat(api().send("POST", unknown, null, body("Orders", DESTINATION))
                        .status())
                .isEqualTo(404);
    }

    private AdminApi.Answer create(String name, String destination) throws Exception {
        return api().send(
                        "POST", "/api/management/projects/" + projectId + "/endpoints", null, body(name, destination));
    }

    private static String body(String name, String destination) {
        return "{\"name\":\"" + name + "\",\"destinationUrl\":\"" + destination + "\"}";
    }

    private static String idOf(AdminApi.Answer created) {
        assertThat(created.status()).isEqualTo(201);
        return JsonPath.read(created.body(), "$.id");
    }
}
