package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * FR-15's failure side, over real HTTP: when storage fails at any step, the commit included, the answer is 503 and
 * nothing is stored. A 503 here is backed by a rolled-back transaction; in general, a connection lost around the
 * commit can leave its outcome unknown, which is why a 503 never claims that nothing was stored.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
// These tests break the pool's connections on purpose: close the context afterwards, so its pool does not log about
// them while later test classes run.
@DirtiesContext
class WebhookStorageFailureIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final String STORAGE_UNAVAILABLE = "urn:hookferry:problem:storage-unavailable";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @AfterEach
    void removeTestFailures() {
        admin().sql("alter database " + POSTGRES.getDatabaseName() + " with allow_connections true")
                .update();
        jdbc.sql("drop trigger if exists reject_outbox on outbox_message").update();
        jdbc.sql("drop function if exists reject_outbox()").update();
        jdbc.sql("drop trigger if exists fail_at_commit on intake_event").update();
        jdbc.sql("drop function if exists fail_at_commit()").update();
    }

    @Test
    void answers503AndStoresNothingWhenTheOutboxInsertFails(CapturedOutput output) throws Exception {
        jdbc.sql("""
                        create function reject_outbox() returns trigger language plpgsql as $$
                        begin
                            raise exception 'test-only outbox failure';
                        end
                        $$""").update();
        jdbc.sql("create trigger reject_outbox before insert on outbox_message"
                        + " for each row execute function reject_outbox()")
                .update();

        HttpResponse<String> response = post();

        assertStorageUnavailable(response, output);
        assertThat(IntakeFixtures.rows(jdbc, "intake_event"))
                .as("the event, inserted first, is rolled back with the failed outbox insert")
                .isZero();
        assertThat(IntakeFixtures.rows(jdbc, "outbox_message")).isZero();
    }

    @Test
    void answers503AndStoresNothingWhenTheCommitItselfFails(CapturedOutput output) throws Exception {
        // A deferred constraint trigger runs at commit: both inserts succeed, and then the commit fails.
        jdbc.sql("""
                        create function fail_at_commit() returns trigger language plpgsql as $$
                        begin
                            raise exception 'test-only commit failure';
                        end
                        $$""").update();
        jdbc.sql("create constraint trigger fail_at_commit after insert on intake_event"
                        + " deferrable initially deferred for each row execute function fail_at_commit()")
                .update();

        HttpResponse<String> response = post();

        assertStorageUnavailable(response, output);
        assertThat(IntakeFixtures.rows(jdbc, "intake_event")).isZero();
        assertThat(IntakeFixtures.rows(jdbc, "outbox_message")).isZero();
    }

    @Test
    void answers503QuicklyWhilePostgresRefusesConnectionsAnd200OnceItAcceptsThemAgain(CapturedOutput output)
            throws Exception {
        refuseConnections();

        Instant start = Instant.now();
        HttpResponse<String> whileDown = post();
        Duration answeredAfter = Duration.between(start, Instant.now());
        admin().sql("alter database " + POSTGRES.getDatabaseName() + " with allow_connections true")
                .update();
        // The pool reconnects with a backoff of up to its 2 s timeout, so the first requests after recovery may still
        // get 503. Each attempt is a real request, and each 503 one waits for the pool, so the loop needs no sleep.
        Instant recoveryDeadline = Instant.now().plusSeconds(20);
        HttpResponse<String> afterRecovery = post();
        while (afterRecovery.statusCode() == 503 && Instant.now().isBefore(recoveryDeadline)) {
            afterRecovery = post();
        }

        assertStorageUnavailable(whileDown, output);
        assertThat(answeredAfter)
                .as("bounded by the 2 s connection timeout, not by a request deadline")
                .isLessThan(Duration.ofSeconds(10));
        assertThat(afterRecovery.statusCode()).isEqualTo(200);
        assertThat(IntakeFixtures.rows(jdbc, "intake_event")).isOne();
    }

    /** Stops new sessions to the service's database and ends the pool's open ones, as a stopped server would. */
    private void refuseConnections() {
        JdbcClient admin = admin();
        admin.sql("alter database " + POSTGRES.getDatabaseName() + " with allow_connections false")
                .update();
        admin.sql("select count(pg_terminate_backend(pid)) from pg_stat_activity"
                        + " where datname = :database and pid <> pg_backend_pid()")
                .param("database", POSTGRES.getDatabaseName())
                .query(Long.class)
                .single();
    }

    /** A superuser session on the maintenance database, which stays open while the service's database is closed. */
    private static JdbcClient admin() {
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName() + "?", "/postgres?");
        return JdbcClient.create(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private HttpResponse<String> post() throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/hooks/" + ACTIVE_TOKEN))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"secret\":\"test-only-body\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStorageUnavailable(HttpResponse<String> response, CapturedOutput output) {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(JsonPath.<String>read(response.body(), "$.type")).isEqualTo(STORAGE_UNAVAILABLE);
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo("/hooks/***");
        assertThat(response.body()).doesNotContain(ACTIVE_TOKEN, "test-only", "select", "insert");
        assertThat(output)
                .contains("Request failed: storage unavailable")
                .doesNotContain(ACTIVE_TOKEN, "test-only-body");
    }
}
