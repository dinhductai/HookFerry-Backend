package io.github.dinhductai.hookferry.bff.delivery;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The two routes over real HTTP, with a WireMock standing in for Delivery's query API. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class DeliveryRelayIntegrationTest {

    @RegisterExtension
    static final WireMockExtension DELIVERY = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    /** Shorter than the default 30 s, so the timeout test is quick. */
    private static final int RESPONSE_TIMEOUT_MILLIS = 2500;

    @DynamicPropertySource
    static void delivery(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.delivery.url", DELIVERY::baseUrl);
        registry.add("hookferry.delivery.response-timeout", () -> RESPONSE_TIMEOUT_MILLIS + "ms");
    }

    private static final String EVENTS = "/api/delivery/events";
    private static final String EVENT_ID = "0b6e6c1a-9f1e-4c55-8d2b-3c1d2e4f5a6b";
    private static final String EVENT = EVENTS + "/" + EVENT_ID;
    private static final String BODY = "{\"events\":[{\"marker\":\"test-only-body-marker\"}]}";

    /** Headers the JDK client in the BFF sets on every request by itself. */
    private static final Set<String> CLIENT_OWN_HEADERS = Set.of("host", "user-agent", "content-length", "connection");

    @LocalServerPort
    private int port;

    /** Signed in once for the class: every relayed request needs a session from M1-3. */
    private static TestKeycloak.Browser browser;

    @org.junit.jupiter.api.BeforeEach
    void signIn() throws Exception {
        if (browser == null) {
            browser = TestKeycloak.browser(port);
        }
    }

    @Test
    void relaysTheListWithOnlyAcceptAndTheCorrelationIdAndAnswersWithOnlyTheBodysHeaders(CapturedOutput output)
            throws Exception {
        DELIVERY.stubFor(get(urlEqualTo(EVENTS + "?limit=5&test-only-query-marker=1"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("Set-Cookie", "test-only-delivery-cookie=1")
                        .withHeader("Cache-Control", "private")
                        .withHeader("Access-Control-Allow-Origin", "*")
                        .withHeader("X-Test-Only-Delivery", "1")
                        // WireMock sends a body in chunks unless told its length; Delivery sends a short one with it.
                        .withHeader("Content-Length", String.valueOf(BODY.length()))
                        .withBody(BODY)));

        HttpResponse<String> response = send(HttpRequest.newBuilder(bff(EVENTS + "?limit=5&test-only-query-marker=1"))
                .header("Accept", "application/json")
                .header(CorrelationIdFilter.HEADER, "relay-1")
                .header("Cookie", "session=test-only-cookie")
                .header("Authorization", "Bearer test-only-token")
                .header("Proxy-Authorization", "Basic test-only-proxy")
                .header("Forwarded", "for=192.0.2.1;host=test-only.example")
                .header("X-Forwarded-For", "192.0.2.1")
                .header("X-Forwarded-Host", "test-only.example")
                .header("X-Forwarded-Proto", "https")
                .header("Keep-Alive", "timeout=5")
                .header("TE", "trailers")
                .header("Accept-Encoding", "gzip")
                .header("Origin", "http://test-only.example")
                .header("X-Test-Only-Client", "1"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(BODY);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(BODY.length());
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).hasValue("relay-1");
        assertThat(response.headers().map().keySet())
                .doesNotContain("set-cookie", "access-control-allow-origin", "x-test-only-delivery");

        LoggedRequest received = onlyRequestToDelivery();
        assertThat(received.getMethod().getName()).isEqualTo("GET");
        assertThat(received.getUrl()).isEqualTo(EVENTS + "?limit=5&test-only-query-marker=1");
        // The client's Authorization never reaches Delivery: the session's access token does (M1-4).
        assertThat(headerNames(received)).isEqualTo(Set.of("accept", "x-correlation-id", "authorization"));
        assertThat(received.getHeader("Authorization")).isEqualTo("Bearer " + TestKeycloak.ACCESS_TOKEN);
        assertThat(received.getHeader("Accept")).isEqualTo("application/json");
        assertThat(received.getHeader(CorrelationIdFilter.HEADER)).isEqualTo("relay-1");

        assertThat(output.getOut())
                .contains("\"message\":\"Relayed to Delivery\"")
                .contains("\"route\":\"delivery-events\"")
                .contains("\"status\":200")
                .contains("\"outcome\":\"completed\"")
                .contains("\"correlationId\":\"relay-1\"")
                .doesNotContain("test-only-query-marker")
                .doesNotContain("test-only-body-marker")
                .doesNotContain("test-only-cookie")
                .doesNotContain("test-only-token")
                .doesNotContain(TestKeycloak.ACCESS_TOKEN);
    }

    @Test
    void relaysOneEventAndPassesDeliverysErrorsThroughUnchanged(CapturedOutput output) throws Exception {
        String problem =
                "{\"type\":\"urn:hookferry:problem:event-not-found\",\"status\":404,\"correlationId\":\"relay-2\"}";
        DELIVERY.stubFor(get(urlEqualTo(EVENT))
                .willReturn(aResponse()
                        .withStatus(404)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody(problem)));

        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENT)).header(CorrelationIdFilter.HEADER, "relay-2"));

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.body()).isEqualTo(problem);
        assertThat(onlyRequestToDelivery().getUrl()).isEqualTo(EVENT);
        assertThat(output.getOut())
                .contains("\"route\":\"delivery-event\"")
                .contains("\"status\":404")
                .doesNotContain(EVENT_ID);
    }

    @Test
    void relaysARevealAsAPostWithoutAnyBodyToDeliverysRevealPath(CapturedOutput output) throws Exception {
        String revealed = "{\"eventId\":\"" + EVENT_ID + "\",\"headers\":[],\"queryString\":null,\"attempts\":[]}";
        DELIVERY.stubFor(post(urlEqualTo(EVENT + "/reveal"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withHeader("Content-Length", String.valueOf(revealed.length()))
                        .withBody(revealed)));

        HttpResponse<String> response = send(HttpRequest.newBuilder(bff(EVENT + "/reveal"))
                .header(CorrelationIdFilter.HEADER, "reveal-1")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"test-only\":\"body\"}")));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(revealed);
        assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
        LoggedRequest received = onlyRequestToDelivery();
        assertThat(received.getMethod().getName()).isEqualTo("POST");
        assertThat(received.getUrl()).isEqualTo(EVENT + "/reveal");
        assertThat(received.getBodyAsString())
                .as("the client's body is not passed on")
                .isEmpty();
        assertThat(received.getHeader("Authorization")).isEqualTo("Bearer " + TestKeycloak.ACCESS_TOKEN);
        assertThat(output.getOut())
                .contains("\"route\":\"delivery-reveal\"")
                .contains("\"httpMethod\":\"POST\"")
                .doesNotContain(EVENT_ID);
    }

    @Test
    void neverRelaysARevealWithoutTheCsrfTokenOrWithAnotherMethod() throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> withoutCsrf;
        try (HttpClient client = HttpClient.newHttpClient()) {
            withoutCsrf = client.send(
                    HttpRequest.newBuilder(bff(EVENT + "/reveal"))
                            .header("Cookie", browser.cookies())
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }
        HttpResponse<String> get = send(HttpRequest.newBuilder(bff(EVENT + "/reveal")));

        assertThat(withoutCsrf.statusCode()).isEqualTo(403);
        assertThat(get.statusCode()).isEqualTo(405);
        assertThat(DELIVERY.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void createsACorrelationIdWhenTheClientSentNoneAndSendsItToDelivery() throws Exception {
        DELIVERY.stubFor(get(urlEqualTo(EVENTS)).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENTS)).header(CorrelationIdFilter.HEADER, "not valid!"));

        String created =
                response.headers().firstValue(CorrelationIdFilter.HEADER).orElseThrow();
        assertThat(created).isNotEqualTo("not valid!").matches("[0-9a-f-]{36}");
        assertThat(onlyRequestToDelivery().getHeader(CorrelationIdFilter.HEADER))
                .isEqualTo(created);
    }

    @Test
    void relaysHeadAsHead() throws Exception {
        DELIVERY.stubFor(head(urlEqualTo(EVENTS))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")));

        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENTS)).method("HEAD", HttpRequest.BodyPublishers.noBody()));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(response.body()).isEmpty();
        assertThat(onlyRequestToDelivery().getMethod().getName()).isEqualTo("HEAD");
    }

    /**
     * A spelling Spring MVC matches to a route still reaches Delivery as the route's own URL. Since M1-3, Spring
     * Security's firewall refuses a path with a semicolon before any route (see {@link #neverRelaysAnotherPath}).
     */
    @ParameterizedTest
    @ValueSource(strings = {"/api/delivery/%65vents", "/api/delivery/events/%30b6e6c1a-9f1e-4c55-8d2b-3c1d2e4f5a6b"})
    void buildsDeliverysUrlFromTheRouteNeverFromThePathSent(String path) throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> response = send(HttpRequest.newBuilder(bff(path)));

        assertThat(response.statusCode()).as(path).isEqualTo(200);
        assertThat(onlyRequestToDelivery().getUrl()).isIn(EVENTS, EVENT);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/api/delivery/events/..",
                "/api/delivery/events/.",
                "/api/delivery/events/%2E%2E",
                "/api/delivery/events/%2e",
                "/api/delivery/events/a.b",
                "/api/delivery/events/a%3Bb",
                "/api/delivery/events/a%20b",
                "/api/delivery/events/a%2Fb",
                "/api/delivery/events/..%2F..%2Finternal",
                "/api/delivery/events/x/y",
                "/api;x=y/delivery/events",
                "/api/delivery/events;x=y",
                "/api/delivery/events/" + EVENT_ID + ";x=y",
                "/api/delivery/events/",
                "/api/delivery/eventsx",
                "/api/delivery",
                "/api/delivery/runs",
                "/api/management/endpoints",
                "/API/delivery/events",
                "/internal/v1/delivery/endpoints",
                "/v3/api-docs"
            })
    void neverRelaysAnotherPath(String path) throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> response = send(HttpRequest.newBuilder(bff(path)));

        assertThat(response.statusCode()).as(path).isIn(400, 404);
        assertThat(DELIVERY.findAll(anyRequestedFor(anyUrl()))).as(path).isEmpty();
    }

    /** Spring Security's firewall answers a path with a semicolon through the error page, as Problem Details. */
    @Test
    void refusesAPathWithASemicolonAsProblemDetails() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(bff("/api/delivery/events;x=y")));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo("urn:hookferry:problem:bad-request");
        assertThat(response.body()).doesNotContain("x=y");
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "PATCH", "DELETE"})
    void neverRelaysAnotherMethod(String method) throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        for (String path : List.of(EVENTS, EVENT)) {
            HttpResponse<String> response = send(HttpRequest.newBuilder(bff(path))
                    .header(CorrelationIdFilter.HEADER, "method-1")
                    .method(method, HttpRequest.BodyPublishers.ofString("test-only-body")));

            assertThat(response.statusCode()).as(method + " " + path).isEqualTo(405);
            assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(response.headers().firstValue("Allow"))
                    .hasValueSatisfying(
                            allow -> assertThat(allow).contains("GET").contains("HEAD"));
            assertThat(JsonPath.<String>read(response.body(), "$.type"))
                    .isEqualTo("urn:hookferry:problem:method-not-allowed");
            assertThat(JsonPath.<String>read(response.body(), "$.correlationId"))
                    .isEqualTo("method-1");
        }
        assertThat(DELIVERY.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    /** OPTIONS is refused with 405 as the edge refuses it (TD-59, M1-3), and TRACE by Tomcat. */
    @Test
    void refusesOptionsAndTraceWithoutDelivery() throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> options =
                send(HttpRequest.newBuilder(bff(EVENTS)).method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
        HttpResponse<String> trace =
                send(HttpRequest.newBuilder(bff(EVENTS)).method("TRACE", HttpRequest.BodyPublishers.noBody()));

        assertThat(options.statusCode()).isEqualTo(405);
        assertThat(options.headers().firstValue("Allow")).hasValue("GET, HEAD, POST");
        assertThat(JsonPath.<String>read(options.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:method-not-allowed");
        assertThat(trace.statusCode()).isEqualTo(405);
        assertThat(DELIVERY.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void passesAPercentEncodedQueryStringOnUnchanged() throws Exception {
        String query = "?limit=5&x=%E2%9C%93&y=a+b&z=&w=~!$'()*,;:@/?";
        DELIVERY.stubFor(get(urlEqualTo(EVENTS + query)).willReturn(aResponse().withStatus(200)));

        HttpResponse<String> response = send(HttpRequest.newBuilder(bff(EVENTS + query)));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(onlyRequestToDelivery().getUrl()).isEqualTo(EVENTS + query);
    }

    @Test
    void passesNoQueryStringOnForOneEvent() throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        send(HttpRequest.newBuilder(bff(EVENT + "?limit=5")));

        assertThat(onlyRequestToDelivery().getUrl()).isEqualTo(EVENT);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?limit=%zz", "?limit=5%", "?limit=%4", "?x=%G0"})
    void refusesAQueryStringThatIsNotPercentEncoded(String query) throws Exception {
        DELIVERY.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(200)));

        RawHttp.Answer answer = RawHttp.get(port, EVENTS + query, "query-1", browser.headerLines());

        assertThat(answer.status()).as(query).isEqualTo(400);
        assertThat(answer.head()).containsIgnoringCase("Content-Type: application/problem+json");
        assertThat(answer.body())
                .contains("\"type\":\"urn:hookferry:problem:invalid-query-string\"")
                .contains("\"instance\":\"" + EVENTS + "\"")
                .contains("\"correlationId\":\"query-1\"")
                .doesNotContain(query.substring(1));
        assertThat(DELIVERY.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
            value = Fault.class,
            names = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "RANDOM_DATA_THEN_CLOSE"})
    void answers502WhenNoStatusLineArrives(Fault fault, CapturedOutput output) throws Exception {
        DELIVERY.stubFor(get(urlEqualTo(EVENT)).willReturn(aResponse().withFault(fault)));

        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENT)).header(CorrelationIdFilter.HEADER, "relay-502"));

        assertThat(response.statusCode()).as(fault.name()).isEqualTo(502);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:upstream-unavailable");
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo(EVENTS);
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("relay-502");
        assertThat(response.body()).doesNotContain("127.0.0.1").doesNotContain(EVENT_ID);
        assertThat(output.getOut())
                .contains("\"outcome\":\"unavailable\"")
                .contains("\"status\":502")
                .doesNotContain(DELIVERY.baseUrl())
                .doesNotContain(EVENT_ID);
    }

    @Test
    void answers504WhenDeliverySendsNoStatusLineInTime(CapturedOutput output) throws Exception {
        DELIVERY.stubFor(get(urlEqualTo(EVENTS))
                .willReturn(aResponse().withStatus(200).withFixedDelay(RESPONSE_TIMEOUT_MILLIS + 1000)));

        long started = System.nanoTime();
        HttpResponse<String> response =
                send(HttpRequest.newBuilder(bff(EVENTS)).header(CorrelationIdFilter.HEADER, "relay-504"));
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - started).toMillis();

        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:upstream-timeout");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId")).isEqualTo("relay-504");
        assertThat(elapsedMillis).isBetween((long) RESPONSE_TIMEOUT_MILLIS, (long) RESPONSE_TIMEOUT_MILLIS + 900);
        assertThat(output.getOut()).contains("\"outcome\":\"timeout\"").contains("\"status\":504");
    }

    private URI bff(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(browser.apply(request).build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static LoggedRequest onlyRequestToDelivery() {
        List<LoggedRequest> requests = DELIVERY.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        return requests.getFirst();
    }

    /** The headers Delivery received, less those the JDK client sets on every request by itself. */
    private static Set<String> headerNames(LoggedRequest request) {
        return request.getAllHeaderKeys().stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .filter(name -> !CLIENT_OWN_HEADERS.contains(name))
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
