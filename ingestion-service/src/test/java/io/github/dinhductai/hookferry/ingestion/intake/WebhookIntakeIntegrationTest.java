package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_ENDPOINT;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.DELETED_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.DISABLED_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.UNKNOWN_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The intake service against a real PostgreSQL: the token lookup and the one-transaction store. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Testcontainers
class WebhookIntakeIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);

    @Autowired
    private WebhookIntake intake;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @AfterEach
    void removeTestTriggers() {
        jdbc.sql("drop trigger if exists reject_outbox on outbox_message").update();
        jdbc.sql("drop function if exists reject_outbox()").update();
    }

    @Test
    void findsAnActiveEndpointByItsToken() {
        assertThat(intake.activeEndpointFor(ACTIVE_TOKEN)).isEqualTo(ACTIVE_ENDPOINT);
    }

    @ParameterizedTest
    @ValueSource(strings = {UNKNOWN_TOKEN, DISABLED_TOKEN, DELETED_TOKEN, ""})
    void treatsUnknownDisabledAndDeletedEndpointsAlike(String token) {
        assertThatThrownBy(() -> intake.activeEndpointFor(token))
                .isInstanceOf(UnknownEndpointException.class)
                .message()
                .doesNotContain(token.isEmpty() ? "test-only" : token);
    }

    @Test
    void storesTheEventAndItsPendingOutboxRecordTogether() {
        byte[] body = {1, 2, 3};

        UUID eventId = intake.accept(webhook(body));

        assertThat(IntakeFixtures.event(jdbc, eventId))
                .containsEntry("endpoint_id", ACTIVE_ENDPOINT)
                .containsEntry("body_size", 3);
        assertThat((byte[]) IntakeFixtures.event(jdbc, eventId).get("body_sha256"))
                .isEqualTo(IntakeFixtures.sha256(body));
        assertThat(IntakeFixtures.outboxOf(jdbc, eventId))
                .containsEntry("message_type", "event.accepted")
                .containsEntry("status", "PENDING");
    }

    @Test
    void rollsBackTheEventWhenItsOutboxRecordCannotBeStored() {
        jdbc.sql("""
                        create function reject_outbox() returns trigger language plpgsql as $$
                        begin
                            raise exception 'test-only outbox failure';
                        end
                        $$""").update();
        jdbc.sql("create trigger reject_outbox before insert on outbox_message"
                        + " for each row execute function reject_outbox()")
                .update();

        assertThatThrownBy(() -> intake.accept(webhook(new byte[] {1}))).isInstanceOf(DataAccessException.class);

        assertThat(rows(jdbc, "intake_event"))
                .as("the event, inserted before the outbox record failed, is rolled back")
                .isZero();
        assertThat(rows(jdbc, "outbox_message")).isZero();
    }

    private static ReceivedWebhook webhook(byte[] body) {
        return new ReceivedWebhook(
                ACTIVE_ENDPOINT,
                Instant.parse("2026-11-29T10:00:00Z"),
                "test-correlation",
                "127.0.0.1",
                null,
                List.of(new ReceivedHeader("Content-Type", "application/octet-stream")),
                "application/octet-stream",
                body,
                null);
    }
}
