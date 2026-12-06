package io.github.dinhductai.hookferry.ingestion;

import static org.assertj.core.api.Assertions.as;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What stops the service at startup, and that the message names the setting without printing a secret. */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class StartupChecksIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @Test
    void stopsBeforeConnectingWhenTheDatabasePasswordIsMissing(CapturedOutput output) {
        String[] withoutPassword = {
            "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
            "--spring.datasource.username=" + POSTGRES.getUsername(),
            "--server.port=0"
        };

        assertThatThrownBy(() -> startAndStopWith(withoutPassword))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage)
                .isEqualTo("Required secrets are missing: INGESTION_DB_PASSWORD."
                        + " Set them in deploy/.env (see README.md) or as environment variables.");

        // Only the starting thread's lines: pools of other test classes' cached contexts log from their own threads.
        assertThat(output.getOut().lines().filter(line -> line.contains("\"thread\":{\"name\":\"main\"}")))
                .as("no connection attempt")
                .noneMatch(line -> line.contains("HikariPool"));
    }

    @ParameterizedTest
    @CsvSource({
        "'', Required secrets are missing: HOOKFERRY_INGESTION_CLIENT_SECRET.",
        "test-only-short-secret, HOOKFERRY_INGESTION_CLIENT_SECRET must be at least 32 characters",
        "test-only-secret-with-a-dot.0123456789, HOOKFERRY_INGESTION_CLIENT_SECRET must be at least 32 characters"
    })
    void stopsWithoutAValidClientSecretAndWithoutPrintingIt(String secret, String message, CapturedOutput output) {
        assertThatThrownBy(() -> startAndStop("--hookferry.service-account.client-secret=" + secret))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage, as(InstanceOfAssertFactories.STRING))
                .startsWith(message);

        assertThat(output).doesNotContain("test-only-short-secret", "test-only-secret-with-a-dot");
    }

    @Test
    void stopsWithoutAUsableTokenEndpoint() {
        assertThatThrownBy(() -> startAndStop("--hookferry.service-account.token-uri=/realms/hookferry/token"))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage)
                .isEqualTo("hookferry.service-account.token-uri (HOOKFERRY_TOKEN_URI) must be an absolute http or"
                        + " https URL");
    }

    @ParameterizedTest
    @CsvSource({
        "spring.rabbitmq.username, RABBITMQ_DEFAULT_USER",
        "spring.rabbitmq.password, RABBITMQ_DEFAULT_PASS",
        "spring.rabbitmq.virtual-host, RABBITMQ_DEFAULT_VHOST"
    })
    void stopsWithoutTheBrokerLoginAndWithoutPrintingIt(String property, String variable, CapturedOutput output) {
        assertThatThrownBy(() -> startAndStop("--" + property + "="))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage)
                .isEqualTo("Required secrets are missing: " + variable + "."
                        + " Set them in deploy/.env (see README.md) or as environment variables.");

        assertThat(output).doesNotContain("test-only-password-not-a-secret");
    }

    @ParameterizedTest
    @CsvSource({"0", "8388609", "9MB", "16MB", "2147483639"})
    void refusesABodyLimitThatOneBrokerMessageCannotCarry(String maxBodySize) {
        assertThatThrownBy(() -> startAndStop("--hookferry.ingestion.max-body-size=" + maxBodySize))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage, as(InstanceOfAssertFactories.STRING))
                .startsWith("hookferry.ingestion.max-body-size (HOOKFERRY_INGESTION_MAX_BODY_BYTES) must be between 1"
                        + " and 8388608 bytes (8 MiB)");
    }

    @ParameterizedTest
    @CsvSource({"1", "8388608", "8MB"})
    void startsWithABodyLimitUpToEightMebibytes(String maxBodySize) {
        assertThatCode(() -> startAndStop("--hookferry.ingestion.max-body-size=" + maxBodySize))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource({
        "hookferry.management.url, ftp://127.0.0.1:8091, hookferry.management.url (HOOKFERRY_MANAGEMENT_URL) must be",
        "hookferry.management.read-timeout, 0s, hookferry.management.read-timeout must be a positive duration",
        "hookferry.management.connect-timeout, -1s, hookferry.management.connect-timeout must be a positive duration",
        "hookferry.config-replica.reconcile-interval, 0s, hookferry.config-replica.reconcile-interval"
    })
    void stopsOnAnInvalidClientOrScheduleSetting(String property, String value, String message) {
        assertThatThrownBy(() -> startAndStop("--" + property + "=" + value))
                .extracting(NestedExceptionUtils::getMostSpecificCause)
                .extracting(Throwable::getMessage, as(InstanceOfAssertFactories.STRING))
                .startsWith(message);
    }

    private static void startAndStop(String... settings) {
        startAndStopWith(
                Stream.of(TestDatabase.dataSourceArguments(POSTGRES), new String[] {"--server.port=0"}, settings)
                        .flatMap(Stream::of)
                        .toArray(String[]::new));
    }

    private static void startAndStopWith(String... arguments) {
        try (ConfigurableApplicationContext ignored =
                new SpringApplicationBuilder(IngestionServiceApplication.class).run(arguments)) {
            // Started; closing it ends the test's run.
        }
    }
}
