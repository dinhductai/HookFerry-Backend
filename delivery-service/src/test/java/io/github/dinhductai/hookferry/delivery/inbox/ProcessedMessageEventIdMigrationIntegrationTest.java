package io.github.dinhductai.hookferry.delivery.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Flyway V3 on a real PostgreSQL, through Flyway itself, each case in a schema of its own: a database that already
 * holds V2 data, and a new one.
 */
@Testcontainers
class ProcessedMessageEventIdMigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private static final List<String> TABLES_KEPT_AS_THEY_WERE =
            List.of("endpoint_replica", "event", "delivery_run", "delivery_attempt");

    @Test
    void upgradesAPopulatedV2DatabaseKeepingEveryRowAndNoEventIdForTheOldOnes() {
        flyway("upgraded", "2").migrate();
        JdbcClient db = client("upgraded");
        UUID oldMessage = UUID.randomUUID();
        UUID oldEvent = UUID.randomUUID();
        insertV2Rows(db, oldMessage, oldEvent);
        Map<String, String> before = snapshot(db);
        String messagesBefore = db.sql("select (message_id, message_type, processed_at)::text from processed_message")
                .query(String.class)
                .single();

        flyway("upgraded", null).migrate();

        assertThat(appliedVersions("upgraded")).containsExactly("1", "2", "3");
        assertThat(snapshot(db)).as("every other table unchanged").isEqualTo(before);
        assertThat(db.sql("select (message_id, message_type, processed_at)::text from processed_message")
                        .query(String.class)
                        .single())
                .isEqualTo(messagesBefore);
        assertThat(db.sql("select event_id from processed_message where message_id = :id")
                        .param("id", oldMessage)
                        .query()
                        .singleRow())
                .as("never filled in")
                .containsEntry("event_id", null);
        assertThat(db.sql("""
                        select convalidated from pg_constraint
                        where conname = 'processed_message_event_id_required'
                          and conrelid = 'upgraded.processed_message'::regclass""").query(Boolean.class).single())
                .as("NOT VALID: old rows are not checked")
                .isFalse();
        assertThatThrownBy(() -> insertMessage(db, UUID.randomUUID(), null))
                .as("a new row without its event")
                .isInstanceOf(DataIntegrityViolationException.class);
        insertMessage(db, UUID.randomUUID(), oldEvent);
        assertThat(db.sql("select count(*) from processed_message")
                        .query(Long.class)
                        .single())
                .isEqualTo(2);
    }

    @Test
    void migratesANewDatabaseThroughV1V2AndV3() {
        flyway("created", null).migrate();
        JdbcClient db = client("created");

        assertThat(appliedVersions("created")).containsExactly("1", "2", "3");
        assertThat(db.sql("""
                        select is_nullable from information_schema.columns
                        where table_schema = 'created' and table_name = 'processed_message' and column_name = 'event_id'""").query(String.class).single()).isEqualTo("YES");
        assertThatThrownBy(() -> insertMessage(db, UUID.randomUUID(), null))
                .isInstanceOf(DataIntegrityViolationException.class);
        insertMessage(db, UUID.randomUUID(), UUID.randomUUID());
    }

    /** One row in every table, as Delivery wrote them before V3: processed_message without an event ID. */
    private static void insertV2Rows(JdbcClient db, UUID messageId, UUID eventId) {
        UUID runId = UUID.randomUUID();
        db.sql("""
                        insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url,
                                                      config_version, synced_at)
                        values (gen_random_uuid(), gen_random_uuid(), 'test-only', 'ACTIVE',
                                'http://localhost:8099/test-only', 3, now())""").update();
        db.sql("""
                        insert into processed_message (message_id, message_type, processed_at)
                        values (:messageId, 'event.accepted', now())""").param("messageId", messageId).update();
        db.sql("""
                        insert into event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string,
                                           headers, content_type, body, body_size, body_sha256)
                        values (:eventId, gen_random_uuid(), now(), 'test-correlation_v2', '203.0.113.7', 'q=1',
                                '[["X-Test-Only", "v2"]]', 'application/json', '\\x7b7d', 2, sha256('\\x7b7d'))""").param("eventId", eventId).update();
        db.sql("""
                        insert into delivery_run (run_id, event_id, kind, status, next_attempt_at, created_at)
                        values (:runId, :eventId, 'INITIAL', 'QUEUED', now(), now())""").param("runId", runId).param("eventId", eventId).update();
        db.sql("""
                        insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at)
                        values (gen_random_uuid(), :runId, 1, now())""").param("runId", runId).update();
    }

    private static void insertMessage(JdbcClient db, UUID messageId, UUID eventId) {
        db.sql("""
                        insert into processed_message (message_id, message_type, event_id, processed_at)
                        values (:messageId, 'event.accepted', :eventId, now())""").param("messageId", messageId).param("eventId", eventId).update();
    }

    /** Each table's rows as text, in a stable order. */
    private static Map<String, String> snapshot(JdbcClient db) {
        return TABLES_KEPT_AS_THEY_WERE.stream()
                .collect(java.util.stream.Collectors.toMap(
                        table -> table,
                        table -> db.sql("select coalesce(string_agg(t::text, '|' order by t::text), '') from " + table
                                        + " t")
                                .query(String.class)
                                .single()));
    }

    private static List<String> appliedVersions(String schema) {
        return List.of(flyway(schema, null).info().applied()).stream()
                .map(MigrationInfo::getVersion)
                .filter(java.util.Objects::nonNull) // Flyway's own schema-creation entry has no version
                .map(Object::toString)
                .toList();
    }

    private static Flyway flyway(String schema, String target) {
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema)
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private static JdbcClient client(String schema) {
        String url =
                POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema;
        return JdbcClient.create(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }
}
