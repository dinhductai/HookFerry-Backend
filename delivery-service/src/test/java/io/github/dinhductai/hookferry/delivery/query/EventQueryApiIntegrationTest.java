package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.WireMockServer;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestTokens;
import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The query API over real HTTP, against its own PostgreSQL, with every answer checked against the API document. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "hookferry.query.masked-headers=X-Test-Listed")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class EventQueryApiIntegrationTest {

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

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final UUID ENDPOINT = UUID.fromString("e0000000-0000-4000-8000-0000000000e1");
    private static final String API_SECRET = "test-only-api-secret";
    private static final String COOKIE_SECRET = "test-only-cookie-secret";
    private static final String QUERY_SECRET = "test-only-query-secret";
    private static final String DESTINATION_SECRET = "test-only-destination-secret";
    private static final String BODY_MARKER = "test-only-body-marker";

    @LocalServerPort
    private int port;

    private final SingleConnectionDataSource connection = TestDatabase.singleConnection(POSTGRES);
    private final QueryRows rows = new QueryRows(JdbcClient.create(connection));

    @BeforeEach
    void anEndpointAndNoEvents() {
        rows.emptyTables();
        rows.endpoint(ENDPOINT, "test-only endpoint");
    }

    @AfterEach
    void closeTheTestConnection() {
        connection.destroy();
    }

    @Test
    void listsNoEventsAsAnEmptyList() throws Exception {
        HttpResponse<String> response = get("/api/delivery/events");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.body()).isEqualTo("{\"events\":[],\"nextCursor\":null}");
    }

    @Test
    void listsFiftyByDefaultAndOneToTwoHundredOnRequestNewestFirst() throws Exception {
        List<UUID> tied = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            UUID eventId = UUID.randomUUID();
            // The first three share the newest time: the event ID decides, in PostgreSQL's order.
            Instant receivedAt = i < 3 ? T0 : T0.minusSeconds(i);
            if (i < 3) {
                tied.add(eventId);
            }
            rows.event(eventId, ENDPOINT, receivedAt);
        }

        JsonNode byDefault = json(get("/api/delivery/events"));
        JsonNode one = json(get("/api/delivery/events?limit=1"));
        JsonNode most = json(get("/api/delivery/events?limit=200"));

        assertThat(byDefault.get("events")).hasSize(50);
        assertThat(one.get("events")).hasSize(1);
        assertThat(most.get("events")).hasSize(200);
        List<String> firstThree = List.of(
                most.get("events").get(0).get("eventId").asString(),
                most.get("events").get(1).get("eventId").asString(),
                most.get("events").get(2).get("eventId").asString());
        assertThat(firstThree)
                .containsExactlyElementsOf(tied.stream()
                        .map(UUID::toString)
                        .sorted(Comparator.reverseOrder())
                        .toList());
        assertThat(most.get("events").get(3).get("receivedAt").asString()).isEqualTo("2026-11-30T09:59:57Z");
    }

    @Test
    void followsTheCursorThroughEveryEventOnceWhileNewOnesArrive() throws Exception {
        List<String> stored = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            UUID eventId = UUID.randomUUID();
            // Five share one time, so pages end inside a tie.
            rows.event(eventId, ENDPOINT, i < 5 ? T0 : T0.minusSeconds(i));
            stored.add(eventId.toString());
        }

        List<String> seen = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String before = "";
        while (true) {
            JsonNode page = json(get("/api/delivery/events?limit=3" + before));
            page.get("events").forEach(event -> seen.add(event.get("eventId").asString()));
            sizes.add(page.get("events").size());
            if (page.get("nextCursor").isNull()) {
                break;
            }
            before = "&before=" + page.get("nextCursor").asString();
            rows.event(UUID.randomUUID(), ENDPOINT, T0.plusSeconds(1));
        }

        assertThat(sizes).containsExactly(3, 3, 1);
        assertThat(seen).containsExactlyInAnyOrderElementsOf(stored);
        assertThat(json(get("/api/delivery/events?limit=9")).get("nextCursor").isNull())
                .as("a page that ends with the oldest event")
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"before=", "before", "before=five", "before=five&before=five"})
    void refusesACursorItDidNotReturn(String query) throws Exception {
        HttpResponse<String> response = get("/api/delivery/events?" + query, "query-api-cursor");

        assertProblem(response, 400, "invalid-cursor", "query-api-cursor");
        assertThat(response.body()).doesNotContain("five");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "limit=",
                "limit",
                "limit=0",
                "limit=201",
                "limit=-1",
                "limit=%2B5",
                "limit=05",
                "limit=5.0",
                "limit=five",
                "limit=5&limit=6",
                "limit=5&limit=",
                "limit=%205",
                "limit=99999999999999999999"
            })
    void refusesAMalformedEmptyRepeatedOrOutOfRangeLimit(String query) throws Exception {
        HttpResponse<String> response = get("/api/delivery/events?" + query, "query-api-limit");

        assertProblem(response, 400, "invalid-limit", "query-api-limit");
        assertThat(response.body()).doesNotContain("five").doesNotContain("201").doesNotContain("99999");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1-1-1-1-1",
                "5c000000000040008000000000000003",
                "%7B5c000000-0000-4000-8000-000000000003%7D",
                "5c000000-0000-4000-8000-0000000000031",
                "test-only-not-an-id"
            })
    void refusesAnEventIdThatIsNotACanonicalUuid(String eventId) throws Exception {
        HttpResponse<String> response = get("/api/delivery/events/" + eventId, "query-api-id");

        assertProblem(response, 400, "invalid-event-id", "query-api-id");
        assertThat(response.body()).doesNotContain("test-only-not-an-id").doesNotContain("1-1-1-1-1");
    }

    @Test
    void answersAnUnknownEventWith404AndAcceptsEitherCase() throws Exception {
        UUID eventId = UUID.randomUUID();
        rows.event(eventId, ENDPOINT, T0);

        assertProblem(
                get("/api/delivery/events/" + UUID.randomUUID(), "query-api-404"),
                404,
                "event-not-found",
                "query-api-404");
        assertThat(get("/api/delivery/events/" + eventId.toString().toUpperCase())
                        .statusCode())
                .isEqualTo(200);
    }

    @Test
    void showsEveryRunStateTheLatestAttemptAndNullsForWhatIsUnknown() throws Exception {
        UUID queued = event(T0.minusSeconds(1), "QUEUED", 0);
        UUID inProgress = event(T0.minusSeconds(2), "IN_PROGRESS", 1);
        rows.attemptInFlight(runOf(inProgress), 1, T0);
        UUID succeeded = event(T0.minusSeconds(3), "SUCCEEDED", 1);
        rows.attempt(runOf(succeeded), 1, T0, "SUCCEEDED", 200, "[]", new byte[0], null);
        UUID failed = event(T0.minusSeconds(4), "FAILED", 1);
        rows.attempt(runOf(failed), 1, T0, "HTTP_ERROR", 500, "[]", "x".getBytes(StandardCharsets.UTF_8), null);
        UUID interruptedThenInFlight = event(T0.minusSeconds(5), "IN_PROGRESS", 2);
        rows.attempt(runOf(interruptedThenInFlight), 1, T0, "INTERRUPTED", null, null, null, "LEASE_EXPIRED");
        rows.attemptInFlight(runOf(interruptedThenInFlight), 2, T0.plusSeconds(65));
        UUID unknownEndpoint = UUID.randomUUID();
        rows.event(unknownEndpoint, UUID.randomUUID(), T0.minusSeconds(6));

        JsonNode events = json(get("/api/delivery/events")).get("events");

        assertThat(events.get(0).get("latestRun").get("status").asString()).isEqualTo("QUEUED");
        assertThat(events.get(0).get("latestRun").get("lastAttempt").isNull()).isTrue();
        assertThat(events.get(0).get("latestRun").get("nextAttemptAt").asString())
                .isEqualTo("2026-11-30T09:59:59Z");
        assertThat(events.get(1).get("latestRun").get("nextAttemptAt").isNull()).isTrue();
        JsonNode inFlight = events.get(1).get("latestRun").get("lastAttempt");
        assertThat(inFlight.get("finishedAt").isNull()).isTrue();
        assertThat(inFlight.get("outcome").isNull()).isTrue();
        assertThat(inFlight.get("statusCode").isNull()).isTrue();
        assertThat(events.get(2)
                        .get("latestRun")
                        .get("lastAttempt")
                        .get("statusCode")
                        .asInt())
                .isEqualTo(200);
        assertThat(events.get(3).get("latestRun").get("status").asString()).isEqualTo("FAILED");
        JsonNode latest = events.get(4).get("latestRun");
        assertThat(latest.get("attemptCount").asInt()).isEqualTo(2);
        assertThat(latest.get("lastAttempt").get("attemptNumber").asInt()).isEqualTo(2);
        assertThat(latest.get("lastAttempt").get("startedAt").asString()).isEqualTo("2026-11-30T10:01:05Z");
        assertThat(latest.get("lastAttempt").get("outcome").isNull()).isTrue();
        assertThat(events.get(5).get("endpointName").isNull()).as("no replica").isTrue();
        assertThat(events.get(5).get("latestRun").isNull()).as("no run").isTrue();
        assertThat(events.get(0).get("endpointName").asString()).isEqualTo("test-only endpoint");
        assertMatchesSchema(json(get("/api/delivery/events")), "EventList");
    }

    @Test
    void masksSensitiveHeadersAndQueryValuesAndShowsAttemptsWithTheirResponses(CapturedOutput output) throws Exception {
        UUID eventId = UUID.randomUUID();
        rows.event(
                eventId,
                ENDPOINT,
                T0,
                """
                [["Authorization", "Bearer %1$s"], ["authorization", "Basic %1$s"], ["X-API-KEY", "%1$s"],
                 ["X-Test-Only", "first"], ["x-test-only", "second"], ["Cookie", "sid=%2$s"], ["x-test-listed", "%1$s"],
                 ["Referer", "https://user:%3$s@x.test/p"], ["Content-Type", "application/json"]]""".formatted(API_SECRET, COOKIE_SECRET, DESTINATION_SECRET),
                "token=%1$s&%%61pi_key=%1$s&page=2&page=3&sig=%1$s&next=%%2Fcb%%3Faccess_token%%3D%1$s"
                        .formatted(QUERY_SECRET),
                ("{\"marker\":\"" + BODY_MARKER + "\"}").getBytes(StandardCharsets.UTF_8));
        UUID runId = UUID.randomUUID();
        rows.run(runId, eventId, "INITIAL", "SUCCEEDED", 2, T0);
        rows.attempt(runId, 1, T0, "INTERRUPTED", null, null, null, "LEASE_EXPIRED");
        rows.attempt(
                runId,
                2,
                T0.plusSeconds(70),
                "SUCCEEDED",
                204,
                "[[\"set-cookie\", \"s=%1$s\"], [\"location\", \"https://user:%2$s@x.test/\"], [\"x-test-only\", \"r\"]]"
                        .formatted(COOKIE_SECRET, DESTINATION_SECRET),
                new byte[0],
                null);

        HttpResponse<String> response = get("/api/delivery/events/" + eventId);
        JsonNode detail = json(response);

        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(headerLines(detail.get("headers")))
                .containsExactly(
                        "Authorization: Bearer ***",
                        "authorization: Basic ***",
                        "X-API-KEY: ***",
                        "X-Test-Only: first",
                        "x-test-only: second",
                        "Cookie: ***",
                        "x-test-listed: ***",
                        "Referer: ***",
                        "Content-Type: application/json");
        assertThat(detail.get("queryString").asString())
                .isEqualTo("token=***&%61pi_key=***&page=2&page=3&sig=***&next=***");
        assertThat(detail.get("body").get("data").asString())
                .as("bodies are not masked")
                .contains(BODY_MARKER);
        JsonNode attempts = detail.get("runs").get(0).get("attempts");
        assertThat(attempts.get(0).get("responseHeaders").isNull())
                .as("no response")
                .isTrue();
        assertThat(attempts.get(0).get("responseExcerpt").isNull())
                .as("no response")
                .isTrue();
        assertThat(attempts.get(0).get("errorDetail").asString()).isEqualTo("LEASE_EXPIRED");
        assertThat(headerLines(attempts.get(1).get("responseHeaders")))
                .containsExactly("set-cookie: ***", "location: ***", "x-test-only: r");
        assertThat(JSON.writeValueAsString(attempts.get(1).get("responseExcerpt")))
                .as("an empty response body")
                .isEqualTo("{\"encoding\":\"utf-8\",\"data\":\"\",\"size\":0}");
        assertThat(response.body())
                .doesNotContain(API_SECRET)
                .doesNotContain(COOKIE_SECRET)
                .doesNotContain(QUERY_SECRET)
                .doesNotContain(DESTINATION_SECRET);
        assertNoDestination(detail);
        assertMatchesSchema(detail, "EventDetail");
        assertThat(output.getOut())
                .doesNotContain(API_SECRET)
                .doesNotContain(COOKIE_SECRET)
                .doesNotContain(QUERY_SECRET)
                .doesNotContain(DESTINATION_SECRET)
                .doesNotContain(BODY_MARKER);
    }

    @Test
    void revealsTheMaskedValuesWithAPostAndLogsWhoAskedButNoValue(CapturedOutput output) throws Exception {
        UUID eventId = UUID.randomUUID();
        rows.event(
                eventId,
                ENDPOINT,
                T0,
                "[[\"Authorization\", \"Bearer %1$s\"], [\"Cookie\", \"sid=%2$s\"], [\"X-Test-Only\", \"kept\"]]"
                        .formatted(API_SECRET, COOKIE_SECRET),
                "token=%s&page=2".formatted(QUERY_SECRET),
                ("{\"marker\":\"" + BODY_MARKER + "\"}").getBytes(StandardCharsets.UTF_8));
        UUID runId = UUID.randomUUID();
        rows.run(runId, eventId, "INITIAL", "SUCCEEDED", 1, T0);
        rows.attempt(
                runId,
                1,
                T0,
                "SUCCEEDED",
                200,
                "[[\"set-cookie\", \"s=%s\"]]".formatted(COOKIE_SECRET),
                "ok".getBytes(StandardCharsets.UTF_8),
                null);

        HttpResponse<String> response = post("/api/delivery/events/" + eventId + "/reveal", "reveal-1");
        JsonNode revealed = json(response);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(revealed.get("eventId").asString()).isEqualTo(eventId.toString());
        assertThat(headerLines(revealed.get("headers")))
                .containsExactly(
                        "Authorization: Bearer " + API_SECRET, "Cookie: sid=" + COOKIE_SECRET, "X-Test-Only: kept");
        assertThat(revealed.get("queryString").asString()).isEqualTo("token=" + QUERY_SECRET + "&page=2");
        JsonNode attempt = revealed.get("attempts").get(0);
        assertThat(attempt.get("runId").asString()).isEqualTo(runId.toString());
        assertThat(attempt.get("attemptNumber").asInt()).isEqualTo(1);
        assertThat(headerLines(attempt.get("responseHeaders"))).containsExactly("set-cookie: s=" + COOKIE_SECRET);
        assertThat(response.body()).as("never the body").doesNotContain(BODY_MARKER);
        assertMatchesSchema(revealed, "RevealedEvent");
        assertThat(output.getOut())
                .contains("\"message\":\"Masked values revealed\"")
                .contains("\"eventId\":\"" + eventId + "\"")
                .contains("\"operator\":\"")
                .contains("\"correlationId\":\"reveal-1\"")
                .doesNotContain(API_SECRET)
                .doesNotContain(COOKIE_SECRET)
                .doesNotContain(QUERY_SECRET);
    }

    @Test
    void refusesARevealOfAnUnknownOrMalformedEventOrWithAnotherMethod(CapturedOutput output) throws Exception {
        assertProblem(
                post("/api/delivery/events/" + UUID.randomUUID() + "/reveal", "reveal-2"),
                404,
                "event-not-found",
                "reveal-2");
        assertProblem(post("/api/delivery/events/not-a-uuid/reveal", "reveal-3"), 400, "invalid-event-id", "reveal-3");
        assertThat(get("/api/delivery/events/" + UUID.randomUUID() + "/reveal").statusCode())
                .isEqualTo(405);
        assertThat(output.getOut()).doesNotContain("Masked values revealed");
    }

    @Test
    void masksTheWholeQueryStringWhenItCannotBeClassifiedAndKeepsNoneApartFromEmpty() throws Exception {
        UUID malformed = UUID.randomUUID();
        rows.event(malformed, ENDPOINT, T0, "[]", "x=%zz&token=" + QUERY_SECRET, new byte[0]);
        UUID none = UUID.randomUUID();
        rows.event(none, ENDPOINT, T0, "[]", null, new byte[0]);
        UUID empty = UUID.randomUUID();
        rows.event(empty, ENDPOINT, T0, "[]", "", new byte[0]);

        assertThat(json(get("/api/delivery/events/" + malformed))
                        .get("queryString")
                        .asString())
                .isEqualTo("***");
        assertThat(json(get("/api/delivery/events/" + none)).get("queryString").isNull())
                .isTrue();
        assertThat(json(get("/api/delivery/events/" + empty)).get("queryString").asString())
                .isEmpty();
    }

    @Test
    void classifiesEncodedNamesAtEveryLevelAndMasksTheWholeQueryWhenItCannotBeSure() throws Exception {
        UUID twiceEncoded = UUID.randomUUID();
        rows.event(twiceEncoded, ENDPOINT, T0, "[]", "%2574oken=" + QUERY_SECRET + "&page=2", new byte[0]);
        UUID notUtf8Deeper = UUID.randomUUID();
        rows.event(notUtf8Deeper, ENDPOINT, T0, "[]", "%25FF=1&token=" + QUERY_SECRET, new byte[0]);
        UUID tooDeep = UUID.randomUUID();
        rows.event(tooDeep, ENDPOINT, T0, "[]", "%25252574oken=" + QUERY_SECRET, new byte[0]);

        HttpResponse<String> first = get("/api/delivery/events/" + twiceEncoded);
        HttpResponse<String> second = get("/api/delivery/events/" + notUtf8Deeper);
        HttpResponse<String> third = get("/api/delivery/events/" + tooDeep);

        assertThat(json(first).get("queryString").asString()).isEqualTo("%2574oken=***&page=2");
        assertThat(json(second).get("queryString").asString()).isEqualTo("***");
        assertThat(json(third).get("queryString").asString()).isEqualTo("***");
        for (HttpResponse<String> response : List.of(first, second, third)) {
            assertThat(response.body()).doesNotContain(QUERY_SECRET);
        }
    }

    @Test
    void returnsEveryBodyExactlyAsUtf8OrBase64() throws Exception {
        byte[] large = new byte[8 * 1024 * 1024];
        new Random(8).nextBytes(large);
        List<byte[]> bodies = List.of(
                "{\"café\":\"€\"}".getBytes(StandardCharsets.UTF_8),
                new byte[0],
                new byte[] {(byte) 0xC3, (byte) 0x28},
                "text with a \u0000 NUL".getBytes(StandardCharsets.UTF_8),
                new byte[] {0, 1, 2, (byte) 0xFE, (byte) 0xFF},
                large);
        List<String> encodings = List.of("utf-8", "utf-8", "base64", "base64", "base64", "base64");

        for (int i = 0; i < bodies.size(); i++) {
            UUID eventId = UUID.randomUUID();
            rows.event(eventId, ENDPOINT, T0, "[]", null, bodies.get(i));

            JsonNode body = json(get("/api/delivery/events/" + eventId)).get("body");

            assertThat(body.get("encoding").asString()).as("body %d", i).isEqualTo(encodings.get(i));
            assertThat(body.get("size").asInt()).isEqualTo(bodies.get(i).length);
            byte[] decoded = body.get("encoding").asString().equals("base64")
                    ? Base64.getDecoder().decode(body.get("data").asString())
                    : body.get("data").asString().getBytes(StandardCharsets.UTF_8);
            assertThat(decoded).as("body %d", i).isEqualTo(bodies.get(i));
        }
    }

    @Test
    void neverAnswersWithTheDestinationInTheListOrTheDetail() throws Exception {
        UUID eventId = event(T0, "FAILED", 1);
        rows.attempt(runOf(eventId), 1, T0, "BLOCKED", null, null, null, "HOST_NOT_ALLOWED");

        HttpResponse<String> list = get("/api/delivery/events");
        HttpResponse<String> detail = get("/api/delivery/events/" + eventId);

        assertThat(list.body()).doesNotContain(DESTINATION_SECRET).doesNotContain("localhost:8099");
        assertThat(detail.body()).doesNotContain(DESTINATION_SECRET).doesNotContain("localhost:8099");
        assertNoDestination(json(list));
        assertNoDestination(json(detail));
    }

    @Test
    void answersAClientThatAcceptsNoJsonWithAProblem() throws Exception {
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/api/delivery/events"))
                .header("Accept", "text/html")
                .header(CorrelationIdFilter.HEADER, "query-api-406")
                .build());

        assertProblem(response, 406, "not-acceptable", "query-api-406");
    }

    @Test
    void allowsNoCrossOriginRead() throws Exception {
        HttpResponse<String> read = send(HttpRequest.newBuilder(uri("/api/delivery/events"))
                .header("Origin", "https://test-only.example")
                .build());
        HttpResponse<String> preflight = send(HttpRequest.newBuilder(uri("/api/delivery/events"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "https://test-only.example")
                .header("Access-Control-Request-Method", "GET")
                .build());

        assertThat(read.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        assertThat(preflight.headers().firstValue("Access-Control-Allow-Origin"))
                .isEmpty();
        assertThat(preflight.headers().firstValue("Cache-Control")).hasValue("no-store");
    }

    @Test
    void describesEveryOperationItsParametersAndErrorsInTheApiDocument() throws Exception {
        HttpResponse<String> response = get("/v3/api-docs");
        JsonNode document = json(response);

        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(document.get("openapi").asString()).isEqualTo("3.1.0");
        assertThat(document.get("servers").toString()).isEqualTo("[{\"url\":\"/\"}]");
        assertThat(names(document.get("paths")))
                .containsExactlyInAnyOrder(
                        "/api/delivery/events",
                        "/api/delivery/events/{eventId}",
                        "/api/delivery/events/{eventId}/reveal");
        JsonNode list = document.get("paths").get("/api/delivery/events").get("get");
        JsonNode limit = list.get("parameters").get(0);
        assertThat(limit.get("name").asString()).isEqualTo("limit");
        assertThat(limit.get("in").asString()).isEqualTo("query");
        assertThat(limit.get("required").asBoolean()).isFalse();
        assertThat(limit.get("schema").toString())
                .isEqualTo("{\"type\":\"integer\",\"format\":\"int32\",\"default\":50,\"maximum\":200,\"minimum\":1}");
        assertThat(names(list.get("responses"))).containsExactlyInAnyOrder("200", "400", "500", "503");
        JsonNode detail =
                document.get("paths").get("/api/delivery/events/{eventId}").get("get");
        JsonNode eventId = detail.get("parameters").get(0);
        assertThat(eventId.get("in").asString()).isEqualTo("path");
        assertThat(eventId.get("required").asBoolean()).isTrue();
        assertThat(eventId.get("schema").toString()).isEqualTo("{\"type\":\"string\",\"format\":\"uuid\"}");
        assertThat(names(detail.get("responses"))).containsExactlyInAnyOrder("200", "400", "404", "500", "503");
        JsonNode reveal = document.get("paths")
                .get("/api/delivery/events/{eventId}/reveal")
                .get("post");
        assertThat(names(document.get("paths").get("/api/delivery/events/{eventId}/reveal")))
                .containsExactly("post");
        assertThat(reveal.get("parameters")).hasSize(1);
        assertThat(reveal.get("parameters").get(0).get("in").asString()).isEqualTo("path");
        assertThat(reveal.has("requestBody")).isFalse();
        assertThat(names(reveal.get("responses"))).containsExactlyInAnyOrder("200", "400", "404", "500", "503");
        for (JsonNode operation : List.of(list, detail, reveal)) {
            JsonNode responses = operation.get("responses");
            assertThat(responses.get("200").get("content").has("application/json"))
                    .isTrue();
            for (String status : names(responses)) {
                if (!status.equals("200")) {
                    assertThat(responses
                                    .get(status)
                                    .get("content")
                                    .get("application/problem+json")
                                    .get("schema")
                                    .get("$ref")
                                    .asString())
                            .isEqualTo("#/components/schemas/Problem");
                }
            }
        }
        for (String schema : names(document.get("components").get("schemas"))) {
            assertThat(names(document.get("components")
                            .get("schemas")
                            .get(schema)
                            .get("properties")))
                    .as(schema)
                    .noneMatch(property -> property.toLowerCase().contains("destination"));
        }
        assertThat(names(document.get("components").get("schemas")))
                .containsExactlyInAnyOrder(
                        "EventList",
                        "EventSummary",
                        "LatestRun",
                        "LastAttempt",
                        "EventDetail",
                        "HeaderLine",
                        "EncodedBytes",
                        "RunDetail",
                        "AttemptDetail",
                        "RevealedEvent",
                        "RevealedAttempt",
                        "Problem");
    }

    @Test
    void servesTheApiDocumentAsYamlToo() throws Exception {
        HttpResponse<String> yaml = get("/v3/api-docs.yaml");

        assertThat(yaml.statusCode()).isEqualTo(200);
        assertThat(yaml.headers().firstValue("Content-Type")).hasValue("application/vnd.oai.openapi");
        assertThat(yaml.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(yaml.body()).startsWith("openapi: 3.1.0").contains("/api/delivery/events/{eventId}:");
    }

    @Test
    void answersErrorsInTheDocumentedProblemShape() throws Exception {
        JsonNode problem = json(get("/api/delivery/events/" + UUID.randomUUID()));

        assertThat(names(problem))
                .containsExactlyInAnyOrder("type", "title", "status", "detail", "instance", "correlationId");
        assertMatchesSchema(problem, "Problem");
    }

    // --- Helpers ---

    /** An event with one INITIAL run in the given state. */
    private UUID event(Instant receivedAt, String status, int attempts) {
        UUID eventId = UUID.randomUUID();
        rows.event(eventId, ENDPOINT, receivedAt);
        rows.run(runIdFor(eventId), eventId, "INITIAL", status, attempts, receivedAt);
        return eventId;
    }

    /** A run ID derived from the event's, so a test can find it again. */
    private static UUID runIdFor(UUID eventId) {
        return new UUID(eventId.getMostSignificantBits() ^ 1, eventId.getLeastSignificantBits());
    }

    private static UUID runOf(UUID eventId) {
        return runIdFor(eventId);
    }

    private static void assertProblem(HttpResponse<String> response, int status, String type, String correlationId) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.headers().firstValue(CorrelationIdFilter.HEADER)).hasValue(correlationId);
        JsonNode problem = JSON.readTree(response.body());
        assertThat(problem.get("type").asString()).isEqualTo("urn:hookferry:problem:" + type);
        assertThat(problem.get("status").asInt()).isEqualTo(status);
        assertThat(problem.get("correlationId").asString()).isEqualTo(correlationId);
        assertThat(problem.get("instance").asString()).isIn("/api/delivery/events", "/");
    }

    private static List<String> headerLines(JsonNode lines) {
        List<String> result = new ArrayList<>();
        lines.forEach(line -> result.add(
                line.get("name").asString() + ": " + line.get("value").asString()));
        return result;
    }

    private static void assertNoDestination(JsonNode node) {
        if (node.isObject()) {
            for (String name : names(node)) {
                assertThat(name).doesNotContainIgnoringCase("destination");
                assertNoDestination(node.get(name));
            }
        } else if (node.isArray()) {
            node.forEach(EventQueryApiIntegrationTest::assertNoDestination);
        }
    }

    /**
     * Checks a value against a schema of the API document: every property present and described, types and enums
     * respected, {@code null} only where the schema allows it.
     */
    private void assertMatchesSchema(JsonNode value, String schemaName) throws Exception {
        JsonNode schemas = json(get("/v3/api-docs")).get("components").get("schemas");
        assertMatches(value, schemas.get(schemaName), schemas, schemaName);
    }

    private static void assertMatches(JsonNode value, JsonNode schema, JsonNode schemas, String path) {
        if (schema.has("$ref")) {
            String name = schema.get("$ref").asString().substring("#/components/schemas/".length());
            assertMatches(value, schemas.get(name), schemas, path);
            return;
        }
        if (schema.has("anyOf")) {
            JsonNode options = schema.get("anyOf");
            if (value.isNull()) {
                assertThat(options.toString()).as(path + " allows null").contains("{\"type\":\"null\"}");
            } else {
                assertMatches(value, options.get(0), schemas, path);
            }
            return;
        }
        Set<String> types = new HashSet<>();
        JsonNode type = schema.get("type");
        if (type.isArray()) {
            type.forEach(t -> types.add(t.asString()));
        } else {
            types.add(type.asString());
        }
        if (value.isNull()) {
            assertThat(types).as(path + " allows null").contains("null");
            return;
        }
        if (schema.has("enum")) {
            assertThat(schema.get("enum").toString()).as(path).contains("\"" + value.asString() + "\"");
        }
        if (value.isObject()) {
            assertThat(types).as(path).contains("object");
            assertThat(names(value))
                    .as(path + " properties")
                    .containsExactlyInAnyOrderElementsOf(names(schema.get("properties")));
            List<String> required = new ArrayList<>();
            schema.get("required").forEach(r -> required.add(r.asString()));
            assertThat(names(value)).as(path + " required").containsAll(required);
            for (String name : names(value)) {
                assertMatches(value.get(name), schema.get("properties").get(name), schemas, path + "." + name);
            }
        } else if (value.isArray()) {
            assertThat(types).as(path).contains("array");
            for (JsonNode item : value) {
                assertMatches(item, schema.get("items"), schemas, path + "[]");
            }
        } else if (value.isIntegralNumber()) {
            assertThat(types).as(path).contains("integer");
        } else if (value.isString()) {
            assertThat(types).as(path).contains("string");
        } else {
            throw new AssertionError(path + ": unexpected " + value);
        }
    }

    private static List<String> names(JsonNode object) {
        List<String> names = new ArrayList<>();
        object.propertyNames().forEach(names::add);
        return names;
    }

    private JsonNode json(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isLessThan(500);
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return get(path, "query-api-test");
    }

    private HttpResponse<String> get(String path, String correlationId) throws Exception {
        return send(HttpRequest.newBuilder(uri(path))
                .header(CorrelationIdFilter.HEADER, correlationId)
                .build());
    }

    private HttpResponse<String> post(String path, String correlationId) throws Exception {
        return send(HttpRequest.newBuilder(uri(path))
                .header(CorrelationIdFilter.HEADER, correlationId)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    /** Sends the request with the operator's token (M1-4), unless it carries an Authorization header itself. */
    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        HttpRequest authorized = request.headers().firstValue("Authorization").isPresent()
                ? request
                : HttpRequest.newBuilder(request, (name, value) -> true)
                        .header("Authorization", "Bearer " + TestTokens.operatorToken())
                        .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(authorized, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }
}
