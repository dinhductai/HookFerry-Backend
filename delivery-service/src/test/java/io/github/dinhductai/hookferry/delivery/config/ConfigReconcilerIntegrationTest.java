package io.github.dinhductai.hookferry.delivery.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.DESTINATION_MARKER;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.INTERNAL_TOKEN;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.PATH;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.PROJECT;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.destination;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.endpoint;
import static io.github.dinhductai.hookferry.delivery.config.DeliveryAnswers.list;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.dinhductai.hookferry.delivery.MutableClock;
import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.config.ConfigReconciler.Outcome;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One reconciliation at a time, against a real PostgreSQL and a WireMock that stands in for Management. The schedule is
 * off (src/test/resources/config/application.yaml), so each test runs its reconciliations itself.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class ConfigReconcilerIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @RegisterExtension
    static final WireMockExtension MANAGEMENT = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    /** Shorter than the default 5 s, so the timeout test is quick; the smoke test checks the defaults. */
    private static final int READ_TIMEOUT_MILLIS = 1000;

    @DynamicPropertySource
    static void dataSourceAndManagement(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
        registry.add("hookferry.management.url", MANAGEMENT::baseUrl);
        registry.add("hookferry.management.read-timeout", () -> READ_TIMEOUT_MILLIS + "ms");
    }

    @TestConfiguration
    static class FixedClock {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(T1);
        }
    }

    private static final Instant T1 = Instant.parse("2026-11-29T10:00:00Z");
    private static final Instant T2 = Instant.parse("2026-11-29T10:01:00Z");
    private static final Instant T3 = Instant.parse("2026-11-29T10:02:00Z");

    private static final UUID A = UUID.fromString("1a000000-0000-4000-8000-000000000001");
    private static final UUID B = UUID.fromString("1b000000-0000-4000-8000-000000000002");
    private static final UUID C = UUID.fromString("1c000000-0000-4000-8000-000000000003");
    private static final String DEST_A = destination("a");
    private static final String DEST_A2 = destination("a-moved");
    private static final String DEST_B = destination("b");
    private static final String DEST_C = destination("c");

    private static final String FAILED = "Configuration reconciliation failed";
    private static final String REDIRECT_TARGET = "/test-only-redirect-target";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private ConfigReconciler reconciler;

    @Autowired
    private MutableClock clock;

    @LocalServerPort
    private int port;

    @BeforeEach
    void emptyReplicaAndNoStubs() {
        jdbc.sql("drop trigger if exists reject_test_endpoint on endpoint_replica")
                .update();
        jdbc.sql("drop function if exists reject_test_endpoint()").update();
        jdbc.sql("truncate endpoint_replica").update();
        MANAGEMENT.resetAll();
        clock.set(T1);
    }

    @Test
    void firstReconciliationStoresEveryEndpointIncludingDisabledAndDeletedOnes(CapturedOutput output) {
        answer(list(
                endpoint(A, 3, "ACTIVE", DEST_A),
                endpoint(B, 1, "DISABLED", DEST_B),
                endpoint(C, 7, "DELETED", DEST_C)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica())
                .containsExactly(
                        new Row(A, PROJECT, "Endpoint 3", "ACTIVE", DEST_A, 3, T1),
                        new Row(B, PROJECT, "Endpoint 1", "DISABLED", DEST_B, 1, T1),
                        new Row(C, PROJECT, "Endpoint 7", "DELETED", DEST_C, 7, T1));
        assertThat(output)
                .contains("Configuration replica reconciled")
                .doesNotContain(FAILED, DESTINATION_MARKER, "test-only-password", INTERNAL_TOKEN);
    }

    @Test
    void appliesAStrictlyNewerVersionAndRecordsWhenItWasApplied() {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        clock.set(T2);
        reconciler.reconcile();
        Row unchanged = replica().getFirst();
        answer(list(endpoint(A, 2, "DISABLED", DEST_A2)));
        clock.set(T3);

        reconciler.reconcile();

        assertThat(unchanged)
                .as("synced_at is when a version was applied, not when Management was last asked")
                .isEqualTo(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 2", "DISABLED", DEST_A2, 2, T3));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    void neverOverwritesWithAnEqualOrOlderVersion(long incomingVersion) {
        answer(list(endpoint(A, 2, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        answer(list(endpoint(A, incomingVersion, "DELETED", DEST_A2)));
        clock.set(T2);

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 2", "ACTIVE", DEST_A, 2, T1));
    }

    @Test
    void keepsEndpointsTheAnswerNoLongerLists() {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A), endpoint(B, 1, "ACTIVE", DEST_B)));
        reconciler.reconcile();
        answer(list(endpoint(B, 2, "DELETED", DEST_B)));
        clock.set(T2);

        reconciler.reconcile();

        assertThat(replica())
                .containsExactly(
                        new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1),
                        new Row(B, PROJECT, "Endpoint 2", "DELETED", DEST_B, 2, T2));
    }

    @Test
    void ignoresFieldsItDoesNotKnow() {
        answer("""
                {"endpoints":[{"endpointId":"%s","projectId":"%s","name":"N","configVersion":1,"status":"ACTIVE",
                "destinationUrl":"%s","addedLater":{"x":1}}],"nextCursor":null}""".formatted(A, PROJECT, DEST_A));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "N", "ACTIVE", DEST_A, 1, T1));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"projectId\":\"%s\",\"name\":\"N\","
                        + "\"configVersion\":1,\"status\":\"ARCHIVED\",\"destinationUrl\":\"%s\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"projectId\":\"%s\",\"name\":\"N\","
                        + "\"status\":\"ACTIVE\",\"destinationUrl\":\"%s\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"projectId\":\"%s\",\"name\":\"N\","
                        + "\"configVersion\":-1,\"status\":\"ACTIVE\",\"destinationUrl\":\"%s\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"projectId\":\"%s\",\"name\":\"N\","
                        + "\"configVersion\":1,\"status\":\"ACTIVE\"}"
            })
    void rejectsTheWholeAnswerWhenOneEndpointIsInvalid(String invalidEndpoint, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        answer(list(endpoint(A, 2, "DISABLED", DEST_A2), invalidEndpoint.formatted(PROJECT, DEST_B)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"INVALID_RESPONSE\"", "\"detail\":\"endpoints[1].")
                .doesNotContain(DESTINATION_MARKER, INTERNAL_TOKEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[]", "{}", "{\"endpoints\":null}", "{\"endpoints\":[null]}"})
    void rejectsAnAnswerThatIsNotAnEndpointList(String body, CapturedOutput output) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).isEmpty();
        assertThat(warnings(output)).isOne();
        assertThat(output).contains("\"reason\":\"INVALID_RESPONSE\"");
    }

    @Test
    void leavesTheReplicaUnchangedWhenManagementRefusesTheToken(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(401)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"title\":\"Unauthorized\",\"detail\":\"response-body-marker\"}")));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNAUTHORIZED\"", "\"httpStatus\":401", "keeping the last applied configuration")
                .doesNotContain("response-body-marker", INTERNAL_TOKEN, MANAGEMENT.baseUrl(), DESTINATION_MARKER);
    }

    @Test
    void leavesTheReplicaUnchangedOnAnErrorStatus(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(
                get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(500).withBody("response-body-marker")));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"ERROR_STATUS\"", "\"httpStatus\":500")
                .doesNotContain("response-body-marker");
    }

    @Test
    void rejectsARedirectWithoutFollowingIt(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        String newer = list(endpoint(A, 8, "DELETED", DEST_A2));
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(302)
                        .withHeader("Location", MANAGEMENT.baseUrl() + REDIRECT_TARGET)
                        .withHeader("Content-Type", "application/json")
                        .withBody(newer)));
        MANAGEMENT.stubFor(get(urlEqualTo(REDIRECT_TARGET)).willReturn(okJson(newer)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        MANAGEMENT.verify(0, getRequestedFor(urlEqualTo(REDIRECT_TARGET)));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":302")
                .doesNotContain(REDIRECT_TARGET, DESTINATION_MARKER, INTERNAL_TOKEN);
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 202, 203, 206, 300, 301, 302, 303, 307, 308})
    void rejectsEveryStatusOtherThan200EvenWithAValidNewerList(int status, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(status)
                        .withHeader("Content-Type", "application/json")
                        .withBody(list(endpoint(A, 8, "DELETED", DEST_A2), endpoint(B, 1, "ACTIVE", DEST_B)))));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":" + status)
                .doesNotContain(DESTINATION_MARKER);
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 304})
    void rejectsAStatusWithoutABody(int status, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(output).contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":" + status);
    }

    /**
     * Each body is a list with a valid new endpoint B and endpoint A at a newer version, where one value has the wrong
     * JSON type for the contract. {@code %1$s} is A's ID, {@code %2$s} the project ID, {@code %3$s} a valid destination
     * for A.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            fractional configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":8.9,"status":"ACTIVE","destinationUrl":"%3$s"}
            integral float configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":8.0,"status":"ACTIVE","destinationUrl":"%3$s"}
            exponent configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":8e0,"status":"ACTIVE","destinationUrl":"%3$s"}
            string configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":"8","status":"ACTIVE","destinationUrl":"%3$s"}
            boolean configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":true,"status":"ACTIVE","destinationUrl":"%3$s"}
            numeric name | {"endpointId":"%1$s","projectId":"%2$s","name":5,"configVersion":8,"status":"ACTIVE","destinationUrl":"%3$s"}
            boolean name | {"endpointId":"%1$s","projectId":"%2$s","name":true,"configVersion":8,"status":"ACTIVE","destinationUrl":"%3$s"}
            numeric destinationUrl | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":8,"status":"ACTIVE","destinationUrl":8099}
            numeric status | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":8,"status":1,"destinationUrl":"%3$s"}
            numeric projectId | {"endpointId":"%1$s","projectId":42,"name":"N","configVersion":8,"status":"ACTIVE","destinationUrl":"%3$s"}
            repeated configVersion | {"endpointId":"%1$s","projectId":"%2$s","name":"N","configVersion":1,"configVersion":8,"status":"ACTIVE","destinationUrl":"%3$s"}
            """)
    void rejectsTheWholeListWhenAValueHasTheWrongJsonType(
            String name, String malformedEndpoint, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        String validB = endpoint(B, 1, "ACTIVE", DEST_B);
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(okJson(list(validB, malformedEndpoint.formatted(A, PROJECT, DEST_A2)))));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"INVALID_RESPONSE\"")
                .doesNotContain(DESTINATION_MARKER, INTERNAL_TOKEN);
    }

    @Test
    void leavesTheReplicaUnchangedWhenManagementTimesOut(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(okJson(list(endpoint(A, 2, "DELETED", DEST_A2))).withFixedDelay(3 * READ_TIMEOUT_MILLIS)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output).contains("\"reason\":\"TIMEOUT\"");
    }

    @Test
    void leavesTheReplicaUnchangedWhenTheConnectionBreaks(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output).contains("\"reason\":\"IO_ERROR\"");
    }

    @Test
    void rollsBackEveryRowWhenOneWriteFailsAndAppliesThemOnceItWorksAgain(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        rejectWritesOf(C);
        answer(list(
                endpoint(A, 2, "DISABLED", DEST_A2),
                endpoint(B, 1, "ACTIVE", DEST_B),
                endpoint(C, 1, "ACTIVE", DEST_C)));
        clock.set(T2);

        Outcome failed = reconciler.reconcile();
        List<Row> afterFailure = replica();
        jdbc.sql("drop trigger reject_test_endpoint on endpoint_replica").update();
        clock.set(T3);
        Outcome recovered = reconciler.reconcile();

        assertThat(failed).isEqualTo(Outcome.FAILED);
        assertThat(afterFailure)
                .as("the update of A and the insert of B, written before C failed, are rolled back")
                .containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(output)
                .contains("\"reason\":\"DATABASE\"")
                .doesNotContain("test-only write failure", DESTINATION_MARKER);
        assertThat(recovered).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica())
                .containsExactly(
                        new Row(A, PROJECT, "Endpoint 2", "DISABLED", DEST_A2, 2, T3),
                        new Row(B, PROJECT, "Endpoint 1", "ACTIVE", DEST_B, 1, T3),
                        new Row(C, PROJECT, "Endpoint 1", "ACTIVE", DEST_C, 1, T3));
    }

    @Test
    void recoversOnceManagementAnswersAgain(CapturedOutput output) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
        Outcome failed = reconciler.reconcile();
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));

        Outcome recovered = reconciler.reconcile();

        assertThat(failed).isEqualTo(Outcome.FAILED);
        assertThat(recovered).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, PROJECT, "Endpoint 1", "ACTIVE", DEST_A, 1, T1));
        assertThat(output.getOut().indexOf("Configuration replica reconciled"))
                .isGreaterThan(output.getOut().indexOf(FAILED));
    }

    @Test
    void saysWhetherAnyConfigurationHasBeenAppliedWhenManagementIsDown(CapturedOutput output) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
        reconciler.reconcile();
        String whileEmpty = output.getOut();
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));

        reconciler.reconcile();

        String afterApplying = output.getOut().substring(whileEmpty.length());
        assertThat(whileEmpty)
                .contains("no configuration has been applied yet", "\"replicaState\":\"EMPTY\"")
                .doesNotContain("keeping the last applied configuration");
        assertThat(afterApplying)
                .contains(
                        "keeping the last applied configuration",
                        "\"replicaState\":\"LAST_APPLIED\"",
                        "\"replicaEndpoints\":1",
                        "\"lastAppliedAt\":\"2026-11-29T10:00Z\"")
                .doesNotContain("no configuration has been applied yet");
    }

    @Test
    void sendsTheTokenOnlyInTheAuthorizationHeaderWithACorrelationIdItAlsoLogs(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));

        reconciler.reconcile();
        reconciler.reconcile();

        List<LoggedRequest> requests = MANAGEMENT.findAll(getRequestedFor(urlEqualTo(PATH)));
        assertThat(requests).hasSize(2);
        MANAGEMENT.verify(
                2,
                getRequestedFor(urlEqualTo(PATH))
                        .withHeader("Authorization", equalTo("Bearer " + INTERNAL_TOKEN))
                        .withHeader("Accept", equalTo("application/json"))
                        .withHeader(
                                "X-Correlation-ID",
                                matching("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")));
        String first = requests.get(0).getHeader("X-Correlation-ID");
        String second = requests.get(1).getHeader("X-Correlation-ID");
        assertThat(first).isNotEqualTo(second);
        assertThat(requests.getFirst().getUrl()).isEqualTo(PATH);
        assertThat(output).contains("\"correlationId\":\"" + first + "\"").doesNotContain(INTERNAL_TOKEN);
    }

    @Test
    void noRequestToTheServiceCallsManagement() throws Exception {
        answer(list(endpoint(A, 1, "ACTIVE", DEST_A)));

        int health = statusOf("/actuator/health");
        int events = statusOf("/api/delivery/events");
        int event = statusOf("/api/delivery/events/" + UUID.randomUUID());
        int unknown = statusOf("/test-only-unknown-path");

        assertThat(health).isEqualTo(200);
        // The query API (S9) answers from Delivery's own database only.
        assertThat(events).isEqualTo(200);
        assertThat(event).isEqualTo(404);
        assertThat(unknown).isEqualTo(404);
        MANAGEMENT.verify(0, anyRequestedFor(anyUrl()));
    }

    private void answer(String json) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(json)));
    }

    /** A test-only trigger: any write of this endpoint fails, as a persistence failure partway through would. */
    private void rejectWritesOf(UUID endpointId) {
        jdbc.sql("""
                        create function reject_test_endpoint() returns trigger language plpgsql as $$
                        begin
                            if new.endpoint_id = '%s' then
                                raise exception 'test-only write failure';
                            end if;
                            return new;
                        end
                        $$""".formatted(endpointId)).update();
        jdbc.sql("create trigger reject_test_endpoint before insert or update on endpoint_replica"
                        + " for each row execute function reject_test_endpoint()")
                .update();
    }

    private int statusOf(String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                    .build(),
                            HttpResponse.BodyHandlers.discarding())
                    .statusCode();
        }
    }

    private static long warnings(CapturedOutput output) {
        return output.getOut().lines().filter(line -> line.contains(FAILED)).count();
    }

    private List<Row> replica() {
        return jdbc.sql("""
                        select endpoint_id, project_id, name, status, destination_url, config_version, synced_at
                        from endpoint_replica order by endpoint_id
                        """)
                .query((row, rowNumber) -> new Row(
                        row.getObject("endpoint_id", UUID.class),
                        row.getObject("project_id", UUID.class),
                        row.getString("name"),
                        row.getString("status"),
                        row.getString("destination_url"),
                        row.getLong("config_version"),
                        row.getObject("synced_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private record Row(
            UUID endpointId,
            UUID projectId,
            String name,
            String status,
            String destinationUrl,
            long configVersion,
            Instant syncedAt) {}
}
