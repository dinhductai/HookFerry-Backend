package io.github.dinhductai.hookferry.bff.management;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The BFF's routes to Management's admin API (M1-5), against a WireMock Management. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ManagementRelayIntegrationTest {

    @RegisterExtension
    static final WireMockExtension MANAGEMENT = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void management(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.management.url", MANAGEMENT::baseUrl);
    }

    private static final String ENDPOINT = "/api/management/endpoints/5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51";

    @LocalServerPort
    private int port;

    @BeforeEach
    void management() {
        MANAGEMENT.stubFor(any(anyUrl())
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("ETag", "\"2\"")
                        .withHeader("Location", "/api/management/endpoints/x")
                        .withHeader("X-Internal", "not-for-the-browser")
                        .withBody("{\"version\":2}")));
    }

    @Test
    void relaysAChangeWithItsBodyVersionAndTokenAndPassesBackTheNewVersion() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response = send(browser.apply(request(ENDPOINT + "?ignored=1"))
                .header("Content-Type", "application/json")
                .header("If-Match", "\"1\"")
                .header("X-Other", "stays-behind")
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"name\":\"Payments\"}")));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("ETag")).hasValue("\"2\"");
        assertThat(response.headers().firstValue("Location")).hasValue("/api/management/endpoints/x");
        assertThat(response.headers().firstValue("X-Internal")).isEmpty();
        assertThat(response.body()).isEqualTo("{\"version\":2}");
        LoggedRequest relayed = onlyRequestToManagement();
        assertThat(relayed.getMethod().getName()).isEqualTo("PATCH");
        assertThat(relayed.getUrl()).isEqualTo(ENDPOINT);
        assertThat(relayed.getBodyAsString()).isEqualTo("{\"name\":\"Payments\"}");
        assertThat(relayed.getHeader("If-Match")).isEqualTo("\"1\"");
        assertThat(relayed.getHeader("Content-Type")).startsWith("application/json");
        assertThat(relayed.getHeader("Authorization")).isEqualTo("Bearer " + TestKeycloak.ACCESS_TOKEN);
        assertThat(relayed.containsHeader("X-Other")).isFalse();
        assertThat(relayed.containsHeader("Cookie")).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /api/management/projects",
        "POST, /api/management/projects",
        "DELETE, /api/management/projects/abc-1",
        "POST, /api/management/projects/abc-1/endpoints",
        "POST, /api/management/endpoints/abc-1/disable",
        "POST, /api/management/endpoints/abc-1/rotate-token"
    })
    void relaysEachRouteToTheSamePath(String method, String path) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response =
                send(browser.apply(request(path)).method(method, HttpRequest.BodyPublishers.ofString("{}")));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(onlyRequestToManagement().getUrl()).isEqualTo(path);
    }

    @ParameterizedTest
    @CsvSource({
        "GET, /api/management/other, 404",
        "GET, /api/management/endpoints/abc-1/purge, 404",
        "PUT, /api/management/projects, 405"
    })
    void anythingElseNeverReachesManagement(String method, String path, int status) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response =
                send(browser.apply(request(path)).method(method, HttpRequest.BodyPublishers.noBody()));

        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(MANAGEMENT.getAllServeEvents()).isEmpty();
    }

    @Test
    void refusesABodyOverTheLimit() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);
        byte[] body = new byte[ManagementApiController.MAX_BODY_BYTES + 1];

        HttpResponse<String> response = send(browser.apply(request("/api/management/projects"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:payload-too-large");
        assertThat(MANAGEMENT.getAllServeEvents()).isEmpty();
    }

    @Test
    void aChangeNeedsTheCsrfToken() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response = send(request("/api/management/projects")
                .header("Cookie", browser.cookies())
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"Shop\"}")));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(MANAGEMENT.getAllServeEvents()).isEmpty();
    }

    @Test
    void needsTheAdminRole() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, 300, List.of("default-roles-hookferry"));

        HttpResponse<String> response = send(browser.apply(request("/api/management/projects")));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(MANAGEMENT.getAllServeEvents()).isEmpty();
    }

    @Test
    void needsASession() throws Exception {
        HttpResponse<String> response = send(request("/api/management/projects"));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(MANAGEMENT.getAllServeEvents()).isEmpty();
    }

    private LoggedRequest onlyRequestToManagement() {
        assertThat(MANAGEMENT.getAllServeEvents()).hasSize(1);
        return MANAGEMENT.getAllServeEvents().getFirst().getRequest();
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
