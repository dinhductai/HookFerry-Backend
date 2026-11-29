package io.github.dinhductai.hookferry.management.devseed;

import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.dinhductai.hookferry.management.ManagementServiceApplication;
import io.github.dinhductai.hookferry.management.TestDatabase;
import java.util.UUID;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Starts and stops the whole application against one database, as a developer restarting it would, and checks what
 * the seed leaves behind and what the application logs.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class DevSeederIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private static final String DESTINATION = "http://localhost:8099/hook";
    private static final String CHANGED_DESTINATION = "http://localhost:8099/changed";
    /** The test token from src/test/resources/config/application.yaml. */
    private static final String INTERNAL_TOKEN = "test-only-internal-token-not-a-secret-0123456789";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
    private final String token = newToken();

    @BeforeEach
    void startFromAnEmptyDatabase() {
        jdbc.sql("drop schema public cascade").update();
        jdbc.sql("create schema public").update();
    }

    @Test
    void seedsTheEndpointOnceAndRaisesItsVersionOnlyWhenTheSeedChanges(CapturedOutput output) {
        startAndStop(seed(token, DESTINATION));
        String afterFirstStart = endpointStatusAndVersion();
        startAndStop(seed(token, DESTINATION));
        String afterUnchangedRestart = endpointStatusAndVersion();
        startAndStop(seed(token, CHANGED_DESTINATION));
        String afterChangedRestart = endpointStatusAndVersion();
        startAndStop(seed(token, CHANGED_DESTINATION));

        assertThat(afterFirstStart).isEqualTo("ACTIVE | 1");
        assertThat(afterUnchangedRestart).isEqualTo("ACTIVE | 1");
        assertThat(afterChangedRestart).isEqualTo("ACTIVE | 2");
        assertThat(endpointStatusAndVersion()).isEqualTo("ACTIVE | 2");
        assertThat(count("project")).isOne();
        assertThat(output)
                .contains("Development endpoint seeded", "Development endpoint already up to date")
                .doesNotContain(token, "localhost:8099", INTERNAL_TOKEN, "generated security password");
        assertThat(POSTGRES.getLogs()).doesNotContain(token);
    }

    @Test
    void seedsNothingUnlessEnabled() {
        startAndStop();

        assertThat(count("project")).isZero();
        assertThat(count("endpoint")).isZero();
    }

    @Test
    void refusesATokenThatAnotherEndpointUsesWithoutAnyLogQuotingIt(CapturedOutput output) {
        startAndStop();
        insertOtherEndpointWithToken(token);

        Throwable failure = catchThrowable(() -> startAndStop(seed(token, DESTINATION)));

        // PostgreSQL's own log quotes the value of a duplicate key, so the seeder must refuse before the insert.
        assertThat(POSTGRES.getLogs()).doesNotContain(token);
        assertThat(output).doesNotContain(token);
        assertThat(NestedExceptionUtils.getMostSpecificCause(failure))
                .hasMessage("HOOKFERRY_DEV_SEED_TOKEN is already the ingest token of another endpoint;"
                        + " choose another value");
        assertThat(jdbc.sql("select count(*) from project where id = :id")
                        .param("id", DevSeeder.PROJECT_ID)
                        .query(Long.class)
                        .single())
                .as("the project stored in the same transaction is rolled back")
                .isZero();
    }

    @Test
    void stopsStartupWithoutPrintingAMalformedToken(CapturedOutput output) {
        String malformed = token.substring(0, 40) + "/secret";

        assertThatThrownBy(() -> startAndStop(seed(malformed, DESTINATION)))
                .rootCause()
                .hasMessageStartingWith("HOOKFERRY_DEV_SEED_TOKEN must be");

        assertThat(output).doesNotContain(malformed);
        assertThat(count("endpoint")).isZero();
    }

    @Test
    void stopsStartupBeforeConnectingWhenTheDatabasePasswordIsMissing(CapturedOutput output) {
        String[] withoutPassword = {
            "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "--spring.datasource.username=" + POSTGRES.getUsername(),
            "--server.port=0"
        };

        assertThatThrownBy(() -> startAndStopWith(withoutPassword))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage)
                .isEqualTo("Required secrets are missing: MANAGEMENT_DB_PASSWORD."
                        + " Set them in deploy/.env (see README.md) or as environment variables.");

        assertThat(output).doesNotContain("HikariPool");
    }

    @ParameterizedTest
    @CsvSource({
        "'', Required secrets are missing: HOOKFERRY_INTERNAL_TOKEN.",
        "test-only-short-secret, HOOKFERRY_INTERNAL_TOKEN must be at least 43 characters"
    })
    void stopsStartupWithoutAValidInternalTokenAndWithoutPrintingIt(
            String internalToken, String message, CapturedOutput output) {
        assertThatThrownBy(() -> startAndStop("--hookferry.internal-api.token=" + internalToken))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage, as(InstanceOfAssertFactories.STRING))
                .startsWith(message);

        assertThat(output).doesNotContain("test-only-short-secret");
    }

    private static String[] seed(String token, String destination) {
        return new String[] {
            "--HOOKFERRY_DEV_SEED_ENABLED=true",
            "--HOOKFERRY_DEV_SEED_TOKEN=" + token,
            "--HOOKFERRY_DEV_SEED_DESTINATION=" + destination
        };
    }

    /** Starts the application on this database with these settings, and stops it again: one restart. */
    private static void startAndStop(String... settings) {
        startAndStopWith(
                Stream.of(TestDatabase.dataSourceArguments(POSTGRES), new String[] {"--server.port=0"}, settings)
                        .flatMap(Stream::of)
                        .toArray(String[]::new));
    }

    private static void startAndStopWith(String... arguments) {
        try (ConfigurableApplicationContext ignored =
                new SpringApplicationBuilder(ManagementServiceApplication.class).run(arguments)) {
            // Started, and the seed applied; closing it completes the restart.
        }
    }

    private String endpointStatusAndVersion() {
        return jdbc.sql("select status, config_version from endpoint where id = :id")
                .param("id", DevSeeder.ENDPOINT_ID)
                .query((row, rowNumber) -> row.getString("status") + " | " + row.getLong("config_version"))
                .single();
    }

    private long count(String table) {
        return jdbc.sql("select count(*) from " + table).query(Long.class).single();
    }

    private void insertOtherEndpointWithToken(String ingestToken) {
        UUID projectId = UUID.randomUUID();
        jdbc.sql("insert into project (id, name) values (:id, 'Other')")
                .param("id", projectId)
                .update();
        jdbc.sql("""
                        insert into endpoint (id, project_id, name, source_type, status, ingest_token,
                                              destination_url, config_version)
                        values (:id, :projectId, 'Other', 'GENERIC', 'ACTIVE', :token, 'http://localhost:8099/x', 1)
                        """)
                .param("id", UUID.randomUUID())
                .param("projectId", projectId)
                .param("token", ingestToken)
                .update();
    }

    private static String newToken() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    }
}
