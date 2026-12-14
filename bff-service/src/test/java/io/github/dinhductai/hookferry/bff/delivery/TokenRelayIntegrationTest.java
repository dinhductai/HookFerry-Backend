package io.github.dinhductai.hookferry.bff.delivery;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The operator's access token on the way to Delivery (M1-4): relayed, refreshed before it expires, and a refused or
 * failed refresh; and the role the Delivery routes need.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class TokenRelayIntegrationTest {

    @RegisterExtension
    static final WireMockExtension DELIVERY = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void delivery(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.delivery.url", DELIVERY::baseUrl);
    }

    private static final String EVENTS = "/api/delivery/events";
    private static final String REFRESHED_TOKEN = "test-refreshed-access-token";

    /** Shorter than the BFF's 60 seconds of refresh margin: every request refreshes it. */
    private static final int ABOUT_TO_EXPIRE = 30;

    @LocalServerPort
    private int port;

    private final List<StubMapping> keycloakStubs = new ArrayList<>();

    @BeforeEach
    void delivery() {
        DELIVERY.stubFor(get(urlPathEqualTo(EVENTS))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"events\":[]}")));
    }

    @AfterEach
    void removeKeycloakStubs() {
        keycloakStubs.forEach(TestKeycloak.server()::removeStub);
    }

    @Test
    void relaysTheSessionsAccessTokenAsItIs(CapturedOutput output) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port);

        HttpResponse<String> response = events(browser, "token-1");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(onlyRequestToDelivery().getHeader("Authorization")).isEqualTo("Bearer " + TestKeycloak.ACCESS_TOKEN);
        assertThat(relayLine(output, "token-1")).contains("\"tokenRefreshed\":false");
        assertThat(output.getAll()).doesNotContain(TestKeycloak.ACCESS_TOKEN);
    }

    @Test
    void refreshesATokenAboutToExpireAndKeepsTheNewOne(CapturedOutput output) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, ABOUT_TO_EXPIRE, TestKeycloak.ADMIN_ROLES);
        stubRefresh(aResponse()
                .withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\":\"" + REFRESHED_TOKEN + "\",\"token_type\":\"Bearer\",\"expires_in\":300,"
                        + "\"refresh_token\":\"test-refresh-token-2\"}"));

        int refreshesBefore = refreshRequests().size();

        HttpResponse<String> first = events(browser, "token-2a");
        HttpResponse<String> second = events(browser, "token-2b");

        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(DELIVERY.getAllServeEvents())
                .allSatisfy(event -> assertThat(event.getRequest().getHeader("Authorization"))
                        .isEqualTo("Bearer " + REFRESHED_TOKEN));
        // Once: the refreshed token is kept in the session, and lasts long enough. The BFF authenticates as its client.
        List<LoggedRequest> refreshes = refreshRequests();
        assertThat(refreshes).hasSize(refreshesBefore + 1);
        assertThat(refreshes).allSatisfy(refresh -> {
            assertThat(refresh.getBodyAsString()).contains("refresh_token=test-refresh-token");
            assertThat(refresh.getHeader("Authorization")).startsWith("Basic ");
        });
        assertThat(relayLine(output, "token-2a")).contains("\"tokenRefreshed\":true");
        assertThat(relayLine(output, "token-2b")).contains("\"tokenRefreshed\":false");
        assertThat(output.getAll()).doesNotContain(REFRESHED_TOKEN).doesNotContain("test-refresh-token");
    }

    @Test
    void endsTheSessionWhenKeycloakRefusesTheRefresh(CapturedOutput output) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, ABOUT_TO_EXPIRE, TestKeycloak.ADMIN_ROLES);
        stubRefresh(aResponse()
                .withStatus(400)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":\"invalid_grant\",\"error_description\":\"test-only Session not active\"}"));

        HttpResponse<String> response = events(browser, "token-3");

        assertProblem(response, 401, "urn:hookferry:problem:unauthenticated", "token-3");
        assertThat(DELIVERY.getAllServeEvents()).isEmpty();
        assertThat(session(browser).statusCode()).isEqualTo(401);
        assertThat(output.getAll()).contains("Session ended").doesNotContain("test-only Session not active");
    }

    @Test
    void keepsTheSessionWhenKeycloakCannotRefresh(CapturedOutput output) throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, ABOUT_TO_EXPIRE, TestKeycloak.ADMIN_ROLES);
        stubRefresh(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER));

        HttpResponse<String> response = events(browser, "token-4");

        assertProblem(response, 503, "urn:hookferry:problem:provider-unavailable", "token-4");
        assertThat(DELIVERY.getAllServeEvents()).isEmpty();
        assertThat(session(browser).statusCode()).isEqualTo(200);
        assertThat(output.getAll()).contains("Token refresh failed; the session is kept");
    }

    @Test
    void keepsTheSessionWhenKeycloakAnswersTheRefreshWithAServerError() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, ABOUT_TO_EXPIRE, TestKeycloak.ADMIN_ROLES);
        stubRefresh(aResponse().withStatus(503));

        HttpResponse<String> response = events(browser, "token-5");

        assertProblem(response, 503, "urn:hookferry:problem:provider-unavailable", "token-5");
        assertThat(session(browser).statusCode()).isEqualTo(200);
    }

    @Test
    void refusesAnOperatorWithoutTheRoleAndNeverCallsDelivery() throws Exception {
        TestKeycloak.Browser browser = TestKeycloak.browser(port, 300, List.of("default-roles-hookferry"));

        HttpResponse<String> response = events(browser, "token-6");
        HttpResponse<String> session = session(browser);

        assertProblem(response, 403, "urn:hookferry:problem:forbidden", "token-6");
        assertThat(DELIVERY.getAllServeEvents()).isEmpty();
        assertThat(session.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(session.body(), "$.roles")).containsExactly("default-roles-hookferry");
    }

    @Test
    void refusesARequestWithoutASessionWith401() throws Exception {
        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENTS)).header(CorrelationIdFilter.HEADER, "token-7"));

        assertProblem(response, 401, "urn:hookferry:problem:unauthenticated", "token-7");
        assertThat(DELIVERY.getAllServeEvents()).isEmpty();
    }

    private static List<LoggedRequest> refreshRequests() {
        return TestKeycloak.server()
                .findAll(postRequestedFor(urlPathEqualTo(TestKeycloak.TOKEN_PATH))
                        .withRequestBody(containing("grant_type=refresh_token")));
    }

    private void stubRefresh(com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder answer) {
        keycloakStubs.add(TestKeycloak.server()
                .stubFor(post(urlPathEqualTo(TestKeycloak.TOKEN_PATH))
                        .withRequestBody(containing("grant_type=refresh_token"))
                        .atPriority(1)
                        .willReturn(answer)));
    }

    private HttpResponse<String> events(TestKeycloak.Browser browser, String correlationId) throws Exception {
        return send(
                browser.apply(HttpRequest.newBuilder(bff(EVENTS))).header(CorrelationIdFilter.HEADER, correlationId));
    }

    private HttpResponse<String> session(TestKeycloak.Browser browser) throws Exception {
        return send(browser.apply(HttpRequest.newBuilder(bff("/api/session"))));
    }

    private LoggedRequest onlyRequestToDelivery() {
        assertThat(DELIVERY.getAllServeEvents()).hasSize(1);
        return DELIVERY.getAllServeEvents().getFirst().getRequest();
    }

    private static String relayLine(CapturedOutput output, String correlationId) {
        return output.getOut()
                .lines()
                .filter(line -> line.contains("Relayed to Delivery") && line.contains("\"" + correlationId + "\""))
                .findFirst()
                .orElseThrow();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type, String correlationId) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo(type);
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo(correlationId);
    }

    private URI bff(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
