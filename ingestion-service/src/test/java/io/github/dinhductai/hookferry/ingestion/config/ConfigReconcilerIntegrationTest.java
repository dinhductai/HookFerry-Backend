package io.github.dinhductai.hookferry.ingestion.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.lessThanOrExactly;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.ACCESS_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.CLIENT_SECRET;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.PATH;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.TOKEN_PATH;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.endpoint;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.list;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.listInEpoch;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.sha256Hex;
import static io.github.dinhductai.hookferry.ingestion.config.IngestionAnswers.tokenAnswer;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import io.github.dinhductai.hookferry.ingestion.config.ConfigReconciler.Outcome;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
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
        registry.add("hookferry.service-account.token-uri", () -> MANAGEMENT.baseUrl() + TOKEN_PATH);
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
    private static final UUID EPOCH_1 = UUID.fromString("e1000000-0000-4000-8000-000000000001");
    private static final UUID EPOCH_2 = UUID.fromString("e2000000-0000-4000-8000-000000000002");
    private static final String HASH_A = sha256Hex("test-only-token-a");
    private static final String HASH_A2 = sha256Hex("test-only-token-a-rotated");
    private static final String HASH_B = sha256Hex("test-only-token-b");
    private static final String HASH_C = sha256Hex("test-only-token-c");

    private static final String FAILED = "Configuration reconciliation failed";
    private static final String REDIRECT_TARGET = "/test-only-redirect-target";
    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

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
        jdbc.sql("truncate config_epoch").update();
        MANAGEMENT.resetAll();
        // Expired on arrival, as Spring's 60 s of skew counts it: every call asks for a token, so no test reuses one
        // cached by another. The token tests stub a longer one.
        issueTokens(1);
        clock.set(T1);
    }

    @Test
    void firstReconciliationStoresEveryEndpointIncludingDisabledAndDeletedOnes(CapturedOutput output) {
        answer(list(
                endpoint(A, 3, "ACTIVE", HASH_A),
                endpoint(B, 1, "DISABLED", HASH_B),
                endpoint(C, 7, "DELETED", HASH_C)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A, "GENERIC", "ACTIVE", 3, T1),
                        new Row(B, HASH_B, "GENERIC", "DISABLED", 1, T1),
                        new Row(C, HASH_C, "GENERIC", "DELETED", 7, T1));
        assertThat(jdbc.sql("select octet_length(ingest_token_sha256) from endpoint_replica")
                        .query(Integer.class)
                        .list())
                .containsOnly(32);
        assertThat(output)
                .contains("Configuration replica reconciled")
                .doesNotContain(FAILED, HASH_A, ACCESS_TOKEN, CLIENT_SECRET);
    }

    @Test
    void appliesAStrictlyNewerVersionAndRecordsWhenItWasApplied() {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        clock.set(T2);
        reconciler.reconcile();
        Row unchanged = replica().getFirst();
        answer(list(endpoint(A, 2, "DISABLED", HASH_A2)));
        clock.set(T3);

        reconciler.reconcile();

        assertThat(unchanged)
                .as("synced_at is when a version was applied, not when Management was last asked")
                .isEqualTo(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(replica()).containsExactly(new Row(A, HASH_A2, "GENERIC", "DISABLED", 2, T3));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    void neverOverwritesWithAnEqualOrOlderVersion(long incomingVersion) {
        answer(list(endpoint(A, 2, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        answer(list(endpoint(A, incomingVersion, "DELETED", HASH_A2)));
        clock.set(T2);

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 2, T1));
    }

    @Test
    void keepsEndpointsTheAnswerNoLongerLists() {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A), endpoint(B, 1, "ACTIVE", HASH_B)));
        reconciler.reconcile();
        answer(list(endpoint(B, 2, "DELETED", HASH_B)));
        clock.set(T2);

        reconciler.reconcile();

        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1),
                        new Row(B, HASH_B, "GENERIC", "DELETED", 2, T2));
    }

    @Test
    void keepsComparingVersionsWhileTheEpochStaysTheSame() {
        answer(listInEpoch(EPOCH_1, endpoint(A, 2, "ACTIVE", HASH_A), endpoint(B, 1, "ACTIVE", HASH_B)));
        reconciler.reconcile();
        answer(listInEpoch(EPOCH_1, endpoint(A, 1, "DELETED", HASH_A2)));
        clock.set(T2);

        reconciler.reconcile();

        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A, "GENERIC", "ACTIVE", 2, T1), new Row(B, HASH_B, "GENERIC", "ACTIVE", 1, T1));
        assertThat(heldEpoch()).isEqualTo(EPOCH_1);
    }

    @Test
    void adoptsTheFirstEpochWithoutReplacingAReplicaBuiltBeforeIt() {
        answer(list(endpoint(A, 2, "ACTIVE", HASH_A), endpoint(B, 1, "ACTIVE", HASH_B)));
        reconciler.reconcile();
        answer(listInEpoch(EPOCH_1, endpoint(A, 2, "ACTIVE", HASH_A)));
        clock.set(T2);

        reconciler.reconcile();

        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A, "GENERIC", "ACTIVE", 2, T1), new Row(B, HASH_B, "GENERIC", "ACTIVE", 1, T1));
        assertThat(heldEpoch()).isEqualTo(EPOCH_1);
    }

    @Test
    void replacesTheReplicaWhenTheEpochChanges(CapturedOutput output) {
        answer(listInEpoch(EPOCH_1, endpoint(A, 5, "ACTIVE", HASH_A), endpoint(B, 2, "ACTIVE", HASH_B)));
        reconciler.reconcile();
        // Management's database was reset: its versions started again, and B is gone.
        answer(listInEpoch(EPOCH_2, endpoint(A, 1, "DISABLED", HASH_A2)));
        clock.set(T2);

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A2, "GENERIC", "DISABLED", 1, T2),
                        new Row(B, HASH_B, "GENERIC", "DELETED", 0, T2));
        assertThat(heldEpoch()).isEqualTo(EPOCH_2);
        assertThat(output).contains("configuration epoch changed; the replica was replaced");
    }

    @Test
    void anEndpointTombstonedByANewEpochComesBackAtAnyVersionOfIt() {
        answer(listInEpoch(EPOCH_1, endpoint(A, 5, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        // Management's database was recreated, and asked before its development seed wrote the endpoint again.
        answer(listInEpoch(EPOCH_2));
        clock.set(T2);
        reconciler.reconcile();
        answer(listInEpoch(EPOCH_2, endpoint(A, 1, "ACTIVE", HASH_A)));
        clock.set(T3);

        reconciler.reconcile();

        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T3));
    }

    @Test
    void rejectsAnEpochThatIsNotAUuid(CapturedOutput output) {
        answer(listInEpoch(EPOCH_1, endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        answer("{\"configurationEpoch\":\"not-a-uuid\",\"endpoints\":[]}");

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(heldEpoch()).isEqualTo(EPOCH_1);
        assertThat(output).contains("configurationEpoch is not a UUID").doesNotContain("not-a-uuid");
    }

    private UUID heldEpoch() {
        return jdbc.sql("select epoch from config_epoch").query(UUID.class).single();
    }

    @Test
    void ignoresFieldsItDoesNotKnow() {
        answer("""
                {"endpoints":[{"endpointId":"%s","configVersion":1,"status":"ACTIVE","sourceType":"GENERIC",
                "ingestTokenSha256":"%s","addedLater":{"x":1}}],"nextCursor":null}""".formatted(A, HASH_A));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"endpointId\":\"" + "1b000000-0000-4000-8000-000000000002"
                        + "\",\"configVersion\":1,\"status\":\"PAUSED\",\"sourceType\":\"GENERIC\","
                        + "\"ingestTokenSha256\":\"" + "%s" + "\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"configVersion\":1,\"status\":\"ACTIVE\","
                        + "\"sourceType\":\"GITHUB\",\"ingestTokenSha256\":\"%s\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"status\":\"ACTIVE\","
                        + "\"sourceType\":\"GENERIC\",\"ingestTokenSha256\":\"%s\"}",
                "{\"endpointId\":\"1b000000-0000-4000-8000-000000000002\",\"configVersion\":1,\"status\":\"ACTIVE\","
                        + "\"sourceType\":\"GENERIC\",\"ingestTokenSha256\":\"%s00\"}"
            })
    void rejectsTheWholeAnswerWhenOneEndpointIsInvalid(String invalidEndpoint, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        answer(list(endpoint(A, 2, "DISABLED", HASH_A2), invalidEndpoint.formatted(HASH_B)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"INVALID_RESPONSE\"", "\"detail\":\"endpoints[1].")
                .doesNotContain(HASH_A2, HASH_B, ACCESS_TOKEN);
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
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(401)
                        .withHeader("Content-Type", "application/problem+json")
                        .withBody("{\"title\":\"Unauthorized\",\"detail\":\"response-body-marker\"}")));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNAUTHORIZED\"", "\"httpStatus\":401", "keeping the last applied configuration")
                .doesNotContain("response-body-marker", ACCESS_TOKEN, CLIENT_SECRET, MANAGEMENT.baseUrl(), HASH_A);
    }

    @Test
    void leavesTheReplicaUnchangedOnAnErrorStatus(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(
                get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(500).withBody("response-body-marker")));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"ERROR_STATUS\"", "\"httpStatus\":500")
                .doesNotContain("response-body-marker");
    }

    @Test
    void rejectsARedirectWithoutFollowingIt(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        String newer = list(endpoint(A, 8, "DELETED", HASH_A2));
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(302)
                        .withHeader("Location", MANAGEMENT.baseUrl() + REDIRECT_TARGET)
                        .withHeader("Content-Type", "application/json")
                        .withBody(newer)));
        MANAGEMENT.stubFor(get(urlEqualTo(REDIRECT_TARGET)).willReturn(okJson(newer)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        MANAGEMENT.verify(0, getRequestedFor(urlEqualTo(REDIRECT_TARGET)));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":302")
                .doesNotContain(REDIRECT_TARGET, HASH_A2, ACCESS_TOKEN);
    }

    @ParameterizedTest
    @ValueSource(ints = {201, 202, 203, 206, 300, 301, 302, 303, 307, 308})
    void rejectsEveryStatusOtherThan200EvenWithAValidNewerList(int status, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(aResponse()
                        .withStatus(status)
                        .withHeader("Content-Type", "application/json")
                        .withBody(list(endpoint(A, 8, "DELETED", HASH_A2), endpoint(B, 1, "ACTIVE", HASH_B)))));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":" + status)
                .doesNotContain(HASH_A2, HASH_B);
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 304})
    void rejectsAStatusWithoutABody(int status, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(output).contains("\"reason\":\"UNEXPECTED_STATUS\"", "\"httpStatus\":" + status);
    }

    /**
     * Each body is a list with a valid new endpoint B and endpoint A at a newer version, where one value has the wrong
     * JSON type for the contract. {@code %1$s} is A's ID, {@code %2$s} B's ID, {@code %3$s} a valid hash for A, and
     * {@code %4$s} B's hash.
     */
    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            fractional configVersion | {"endpointId":"%1$s","configVersion":8.9,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            integral float configVersion | {"endpointId":"%1$s","configVersion":8.0,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            exponent configVersion | {"endpointId":"%1$s","configVersion":8e0,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            string configVersion | {"endpointId":"%1$s","configVersion":"8","status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            boolean configVersion | {"endpointId":"%1$s","configVersion":true,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            numeric ingestTokenSha256 | {"endpointId":"%1$s","configVersion":8,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":1111111111111111111111111111111111111111111111111111111111111111}
            numeric status | {"endpointId":"%1$s","configVersion":8,"status":1,"sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            numeric endpointId | {"endpointId":123,"configVersion":8,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            repeated configVersion | {"endpointId":"%1$s","configVersion":1,"configVersion":8,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"%3$s"}
            """)
    void rejectsTheWholeListWhenAValueHasTheWrongJsonType(
            String name, String malformedEndpoint, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        String validB = endpoint(B, 1, "ACTIVE", HASH_B);
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(okJson(list(validB, malformedEndpoint.formatted(A, B, HASH_A2, HASH_B)))));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output)
                .contains("\"reason\":\"INVALID_RESPONSE\"")
                .doesNotContain(HASH_A2, HASH_B, "1".repeat(64), ACCESS_TOKEN);
    }

    @Test
    void leavesTheReplicaUnchangedWhenManagementTimesOut(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH))
                .willReturn(okJson(list(endpoint(A, 2, "DELETED", HASH_A2))).withFixedDelay(3 * READ_TIMEOUT_MILLIS)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output).contains("\"reason\":\"TIMEOUT\"");
    }

    @Test
    void leavesTheReplicaUnchangedWhenTheConnectionBreaks(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(warnings(output)).isOne();
        assertThat(output).contains("\"reason\":\"IO_ERROR\"");
    }

    @Test
    void rollsBackEveryRowWhenOneWriteFailsAndAppliesThemOnceItWorksAgain(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        rejectWritesOf(C);
        answer(list(
                endpoint(A, 2, "DISABLED", HASH_A2),
                endpoint(B, 1, "ACTIVE", HASH_B),
                endpoint(C, 1, "ACTIVE", HASH_C)));
        clock.set(T2);

        Outcome failed = reconciler.reconcile();
        List<Row> afterFailure = replica();
        jdbc.sql("drop trigger reject_test_endpoint on endpoint_replica").update();
        clock.set(T3);
        Outcome recovered = reconciler.reconcile();

        assertThat(failed).isEqualTo(Outcome.FAILED);
        assertThat(afterFailure)
                .as("the update of A and the insert of B, written before C failed, are rolled back")
                .containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(output).contains("\"reason\":\"DATABASE\"").doesNotContain("test-only write failure");
        assertThat(recovered).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica())
                .containsExactly(
                        new Row(A, HASH_A2, "GENERIC", "DISABLED", 2, T3),
                        new Row(B, HASH_B, "GENERIC", "ACTIVE", 1, T3),
                        new Row(C, HASH_C, "GENERIC", "ACTIVE", 1, T3));
    }

    @Test
    void refusesAHashAnotherEndpointHoldsBeforeTheDatabaseCanLogIt(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        answer(list(endpoint(A, 2, "ACTIVE", HASH_A2), endpoint(B, 1, "ACTIVE", HASH_A)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(output).contains("\"reason\":\"REPLICA_CONFLICT\"").doesNotContain(HASH_A, HASH_A2);
        assertThat(POSTGRES.getLogs()).doesNotContain(HASH_A).doesNotContain("duplicate key");
    }

    @Test
    void recoversOnceManagementAnswersAgain(CapturedOutput output) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
        Outcome failed = reconciler.reconcile();
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));

        Outcome recovered = reconciler.reconcile();

        assertThat(failed).isEqualTo(Outcome.FAILED);
        assertThat(recovered).isEqualTo(Outcome.SUCCEEDED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        assertThat(output.getOut().indexOf("Configuration replica reconciled"))
                .isGreaterThan(output.getOut().indexOf(FAILED));
    }

    @Test
    void saysWhetherAnyConfigurationHasBeenAppliedWhenManagementIsDown(CapturedOutput output) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(503)));
        reconciler.reconcile();
        String whileEmpty = output.getOut();
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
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
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));

        reconciler.reconcile();
        reconciler.reconcile();

        List<LoggedRequest> requests = MANAGEMENT.findAll(getRequestedFor(urlEqualTo(PATH)));
        assertThat(requests).hasSize(2);
        MANAGEMENT.verify(
                2,
                getRequestedFor(urlEqualTo(PATH))
                        .withHeader("Authorization", equalTo("Bearer " + ACCESS_TOKEN))
                        .withHeader("Accept", equalTo("application/json"))
                        .withHeader("X-Correlation-ID", matching(UUID_PATTERN.pattern())));
        String first = requests.get(0).getHeader("X-Correlation-ID");
        String second = requests.get(1).getHeader("X-Correlation-ID");
        assertThat(first).isNotEqualTo(second);
        assertThat(requests.getFirst().getUrl()).isEqualTo(PATH);
        assertThat(output).contains("\"correlationId\":\"" + first + "\"").doesNotContain(ACCESS_TOKEN, CLIENT_SECRET);
    }

    @Test
    void asksKeycloakForTheTokenWithTheClientCredentialsGrant() {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));

        reconciler.reconcile();

        String basic = Base64.getEncoder()
                .encodeToString(
                        ("hookferry-ingestion:" + CLIENT_SECRET).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MANAGEMENT.verify(
                1,
                postRequestedFor(urlEqualTo(TOKEN_PATH))
                        .withHeader("Authorization", equalTo("Basic " + basic))
                        .withHeader("Content-Type", matching("application/x-www-form-urlencoded.*"))
                        .withRequestBody(equalTo("grant_type=client_credentials")));
    }

    @Test
    void reusesTheTokenUntilShortlyBeforeItExpires() {
        issueTokens(300);
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));

        reconciler.reconcile();
        reconciler.reconcile();
        reconciler.reconcile();

        MANAGEMENT.verify(3, getRequestedFor(urlEqualTo(PATH)));
        // One, or none when an earlier test of this class left a valid token in the cache.
        MANAGEMENT.verify(lessThanOrExactly(1), postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @Test
    void asksForANewTokenAfterManagementRefusesOne() {
        issueTokens(300);
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(401)));
        reconciler.reconcile();
        MANAGEMENT.resetRequests();
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        MANAGEMENT.verify(1, postRequestedFor(urlEqualTo(TOKEN_PATH)));
    }

    @ParameterizedTest
    @CsvSource({
        "503, '', invalid_token_response",
        // Keycloak's answer to a wrong secret: Spring reads an OAuth2 error only from a 400.
        "401, '{\"error\":\"invalid_client\",\"error_description\":\"response-body-marker\"}', invalid_token_response",
        "400, '{\"error\":\"unauthorized_client\",\"error_description\":\"response-body-marker\"}', unauthorized_client"
    })
    void neverCallsManagementWithoutAToken(int status, String body, String errorCode, CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.resetRequests();
        MANAGEMENT.stubFor(post(urlEqualTo(TOKEN_PATH))
                .willReturn(aResponse()
                        .withStatus(status)
                        .withHeader("Content-Type", "application/json")
                        .withBody(body)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        assertThat(replica()).containsExactly(new Row(A, HASH_A, "GENERIC", "ACTIVE", 1, T1));
        MANAGEMENT.verify(0, getRequestedFor(urlEqualTo(PATH)));
        assertThat(output)
                .contains(
                        "\"reason\":\"TOKEN_UNAVAILABLE\"",
                        "\"httpStatus\":" + status,
                        "\"detail\":\"" + errorCode + "\"",
                        "keeping the last applied configuration")
                .doesNotContain("response-body-marker", CLIENT_SECRET, MANAGEMENT.baseUrl());
    }

    @Test
    void neverCallsManagementWhenKeycloakIsUnreachable(CapturedOutput output) {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        MANAGEMENT.stubFor(
                post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        Outcome outcome = reconciler.reconcile();

        assertThat(outcome).isEqualTo(Outcome.FAILED);
        MANAGEMENT.verify(0, getRequestedFor(urlEqualTo(PATH)));
        assertThat(output)
                .contains("\"reason\":\"TOKEN_UNAVAILABLE\"", "\"detail\":\"invalid_token_response\"")
                .doesNotContain(CLIENT_SECRET, MANAGEMENT.baseUrl());
    }

    @Test
    void acceptsWebhooksWhileKeycloakGivesNoToken() throws Exception {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(503)));
        assertThat(reconciler.reconcile()).isEqualTo(Outcome.FAILED);

        int accepted = statusOf("POST", "/hooks/test-only-token-a");

        assertThat(accepted).isEqualTo(200);
    }

    @Test
    void noRequestToTheServiceCallsManagement() throws Exception {
        answer(list(endpoint(A, 1, "ACTIVE", HASH_A)));
        reconciler.reconcile();
        MANAGEMENT.resetRequests();

        int health = statusOf("GET", "/actuator/health");
        int accepted = statusOf("POST", "/hooks/test-only-token-a");
        int unknown = statusOf("POST", "/hooks/test-only-unknown-token");
        int wrongMethod = statusOf("GET", "/hooks/test-only-token-a");

        assertThat(health).isEqualTo(200);
        assertThat(accepted).as("the webhook path, with the replica's endpoint").isEqualTo(200);
        assertThat(unknown).isEqualTo(404);
        assertThat(wrongMethod).isEqualTo(405);
        MANAGEMENT.verify(0, anyRequestedFor(anyUrl()));
    }

    private void answer(String json) {
        MANAGEMENT.stubFor(get(urlEqualTo(PATH)).willReturn(okJson(json)));
    }

    private static void issueTokens(int expiresInSeconds) {
        MANAGEMENT.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(okJson(tokenAnswer(expiresInSeconds))));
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

    private int statusOf(String method, String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                    .method(method, HttpRequest.BodyPublishers.noBody())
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
                        select endpoint_id, ingest_token_sha256, source_type, status, config_version, synced_at
                        from endpoint_replica order by endpoint_id
                        """)
                .query((row, rowNumber) -> new Row(
                        row.getObject("endpoint_id", UUID.class),
                        HexFormat.of().formatHex(row.getBytes("ingest_token_sha256")),
                        row.getString("source_type"),
                        row.getString("status"),
                        row.getLong("config_version"),
                        row.getObject("synced_at", OffsetDateTime.class).toInstant()))
                .list();
    }

    private record Row(
            UUID endpointId,
            String ingestTokenSha256,
            String sourceType,
            String status,
            long configVersion,
            Instant syncedAt) {}
}
