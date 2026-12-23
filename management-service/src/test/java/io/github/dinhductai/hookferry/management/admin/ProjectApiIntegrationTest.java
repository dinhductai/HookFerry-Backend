package io.github.dinhductai.hookferry.management.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.TestTokens;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The admin API's projects over real HTTP, with the operator's token, against a real PostgreSQL (M1-5, FR-5). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ProjectApiIntegrationTest {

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

    @LocalServerPort
    int port;

    @Autowired
    EndpointRepository endpoints;

    private AdminApi api() {
        return new AdminApi(port);
    }

    @Test
    void createsReadsAndListsAProject() throws Exception {
        AdminApi.Answer created = api().send("POST", "/api/management/projects", null, "{\"name\":\"  My Shop  \"}");

        assertThat(created.status()).isEqualTo(201);
        String id = JsonPath.read(created.body(), "$.id");
        assertThat(created.header("Location")).isEqualTo("/api/management/projects/" + id);
        assertThat(created.header("ETag")).isEqualTo("\"1\"");
        assertThat((String) JsonPath.read(created.body(), "$.name")).isEqualTo("My Shop");

        AdminApi.Answer read = api().send("GET", "/api/management/projects/" + id, null, null);
        assertThat(read.status()).isEqualTo(200);
        assertThat(read.header("ETag")).isEqualTo("\"1\"");

        List<String> listed = JsonPath.read(
                api().send("GET", "/api/management/projects", null, null).body(), "$.projects[*].id");
        assertThat(listed).contains(id);
    }

    @Test
    void renamesOnlyFromTheCurrentVersion() throws Exception {
        String id = createProject("Before");
        String path = "/api/management/projects/" + id;

        AdminApi.Answer renamed = api().send("PATCH", path, "\"1\"", "{\"name\":\"After\"}");
        assertThat(renamed.status()).isEqualTo(200);
        assertThat(renamed.header("ETag")).isEqualTo("\"2\"");
        assertThat((String) JsonPath.read(renamed.body(), "$.name")).isEqualTo("After");

        AdminApi.Answer stale = api().send("PATCH", path, "\"1\"", "{\"name\":\"Lost update\"}");
        assertThat(stale.status()).isEqualTo(412);
        assertThat(stale.problemType()).isEqualTo("urn:hookferry:problem:version-mismatch");

        AdminApi.Answer unconditional = api().send("PATCH", path, null, "{\"name\":\"Blind write\"}");
        assertThat(unconditional.status()).isEqualTo(428);
        assertThat(unconditional.problemType()).isEqualTo("urn:hookferry:problem:version-required");

        assertThat((String) JsonPath.read(api().send("GET", path, null, null).body(), "$.name"))
                .isEqualTo("After");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"name\":\"   \"}", "{\"name\":\"a\\u0007b\"}"})
    void refusesAnInvalidName(String body) throws Exception {
        AdminApi.Answer answer = api().send("POST", "/api/management/projects", null, body);

        assertThat(answer.status()).isEqualTo(400);
        assertThat(answer.problemType()).isEqualTo("urn:hookferry:problem:invalid-request");
    }

    @Test
    void refusesANameOverOneHundredCharacters() throws Exception {
        String name = "n".repeat(101);

        AdminApi.Answer answer = api().send("POST", "/api/management/projects", null, "{\"name\":\"" + name + "\"}");

        assertThat(answer.status()).isEqualTo(400);
        assertThat(createProject("n".repeat(100))).isNotBlank();
    }

    @Test
    void deletingAProjectTurnsItsEndpointsIntoTombstones() throws Exception {
        String id = createProject("To delete");
        UUID endpointId = UUID.randomUUID();
        endpoints.upsert(new EndpointSettings(
                endpointId,
                UUID.fromString(id),
                "Orders",
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                "test-only-token-" + endpointId,
                "http://localhost:9/orders"));
        String path = "/api/management/projects/" + id;

        assertThat(api().send("DELETE", path, "\"2\"", null).status()).isEqualTo(412);
        assertThat(api().send("DELETE", path, "\"1\"", null).status()).isEqualTo(204);

        assertThat(api().send("GET", path, null, null).status()).isEqualTo(404);
        assertThat(api().send("DELETE", path, "\"2\"", null).problemType())
                .isEqualTo("urn:hookferry:problem:project-not-found");
        assertThat(endpoints.findById(endpointId)).hasValueSatisfying(endpoint -> {
            assertThat(endpoint.status()).isEqualTo(EndpointStatus.DELETED);
            assertThat(endpoint.configVersion()).isEqualTo(2);
        });
    }

    @Test
    void anUnknownProjectIsNotFound() throws Exception {
        AdminApi.Answer answer = api().send("GET", "/api/management/projects/" + UUID.randomUUID(), null, null);

        assertThat(answer.status()).isEqualTo(404);
        assertThat(answer.problemType()).isEqualTo("urn:hookferry:problem:project-not-found");
        assertThat((String) JsonPath.read(answer.body(), "$.correlationId")).isNotBlank();
    }

    private String createProject(String name) throws Exception {
        AdminApi.Answer created = api().send("POST", "/api/management/projects", null, "{\"name\":\"" + name + "\"}");
        assertThat(created.status()).isEqualTo(201);
        return JsonPath.read(created.body(), "$.id");
    }

    @Test
    void describesTheAdminApiInOpenApiForTheOperator() throws Exception {
        AdminApi.Answer document = new AdminApi(port).send("GET", "/v3/api-docs", null, null);

        assertThat(document.status()).isEqualTo(200);
        assertThat((String) JsonPath.read(document.body(), "$.openapi")).isEqualTo("3.1.0");
        Map<String, Object> paths = JsonPath.read(document.body(), "$.paths");
        assertThat(paths.keySet())
                .containsExactlyInAnyOrder(
                        "/api/management/projects",
                        "/api/management/projects/{projectId}",
                        "/api/management/projects/{projectId}/endpoints",
                        "/api/management/endpoints/{endpointId}",
                        "/api/management/endpoints/{endpointId}/disable",
                        "/api/management/endpoints/{endpointId}/enable",
                        "/api/management/endpoints/{endpointId}/rotate-token");
        List<String> required = JsonPath.read(document.body(), "$.components.schemas.EndpointView.required");
        assertThat(required)
                .containsExactlyInAnyOrder(
                        "id",
                        "projectId",
                        "name",
                        "sourceType",
                        "status",
                        "ingestToken",
                        "destinationHost",
                        "destination",
                        "maxAttempts",
                        "timeoutSeconds",
                        "maxConcurrentAttempts",
                        "version");
    }
}
