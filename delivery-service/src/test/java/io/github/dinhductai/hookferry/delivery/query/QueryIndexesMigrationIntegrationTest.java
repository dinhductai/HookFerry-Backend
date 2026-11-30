package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Flyway V4 on a real PostgreSQL, through Flyway itself, each case in a schema of its own: a database that already
 * holds V3 data, and a new one.
 */
@Testcontainers
class QueryIndexesMigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private static final List<String> TABLES =
            List.of("endpoint_replica", "processed_message", "event", "delivery_run", "delivery_attempt");

    @Test
    void upgradesAPopulatedV3DatabaseKeepingEveryRowAndColumn() {
        flyway("upgraded", "3").migrate();
        JdbcClient db = client("upgraded");
        insertV3Rows(db);
        Map<String, String> rowsBefore = rows(db);
        Map<String, String> columnsBefore = columns(db, "upgraded");

        flyway("upgraded", null).migrate();

        assertThat(appliedVersions("upgraded")).containsExactly("1", "2", "3", "4");
        assertThat(rows(db)).as("every row unchanged").isEqualTo(rowsBefore);
        assertThat(columns(db, "upgraded")).as("every column unchanged").isEqualTo(columnsBefore);
        assertThat(rowsBefore.values()).allSatisfy(table -> assertThat(table).isNotEmpty());
        assertThat(indexDefinitions(db, "upgraded")).containsExactlyInAnyOrderEntriesOf(expectedIndexes("upgraded"));
    }

    @Test
    void migratesANewDatabaseThroughV4() {
        flyway("created", null).migrate();
        JdbcClient db = client("created");

        assertThat(appliedVersions("created")).containsExactly("1", "2", "3", "4");
        assertThat(indexDefinitions(db, "created")).containsExactlyInAnyOrderEntriesOf(expectedIndexes("created"));
    }

    /** The definitions PostgreSQL keeps, as {@code pg_indexes} prints them. */
    private static Map<String, String> expectedIndexes(String schema) {
        return Map.of(
                "event_newest_first",
                "CREATE INDEX event_newest_first ON " + schema + ".event USING btree (received_at DESC, event_id DESC)",
                "runs_of_event_newest_first",
                "CREATE INDEX runs_of_event_newest_first ON " + schema
                        + ".delivery_run USING btree (event_id, created_at DESC, run_id DESC)");
    }

    private static Map<String, String> indexDefinitions(JdbcClient db, String schema) {
        return db
                .sql("""
                        select indexname, indexdef from pg_indexes
                        where schemaname = :schema
                          and indexname in ('event_newest_first', 'runs_of_event_newest_first')""")
                .param("schema", schema)
                .query((row, rowNumber) -> Map.entry(row.getString("indexname"), row.getString("indexdef")))
                .list()
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /**
     * Rows in every table as Delivery writes them: an endpoint, two events whose message IDs were recorded, one run
     * finished after two attempts with a response, and one run waiting with no attempt.
     */
    private static void insertV3Rows(JdbcClient db) {
        UUID endpointId = UUID.randomUUID();
        db.sql("""
                        insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url,
                                                      config_version, synced_at)
                        values (:endpointId, gen_random_uuid(), 'test-only', 'ACTIVE',
                                'http://localhost:8099/test-only?token=test-only', 3, now())""").param("endpointId", endpointId).update();
        for (int i = 0; i < 2; i++) {
            UUID eventId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            db.sql("""
                            insert into processed_message (message_id, message_type, event_id, processed_at)
                            values (gen_random_uuid(), 'event.accepted', :eventId, now())""").param("eventId", eventId).update();
            db.sql("""
                            insert into event (event_id, endpoint_id, received_at, correlation_id, source_ip,
                                               query_string, headers, content_type, body, body_size, body_sha256)
                            values (:eventId, :endpointId, now() - make_interval(secs => :i), 'test-correlation_v3',
                                    '2001:db8::7', 'q=1', '[["X-Test-Only", "v3"]]', 'application/json',
                                    '\\x7b7d', 2, sha256('\\x7b7d'))""")
                    .param("eventId", eventId)
                    .param("endpointId", endpointId)
                    .param("i", i)
                    .update();
            db.sql("""
                            insert into delivery_run (run_id, event_id, kind, status, destination_url, next_attempt_at,
                                                      attempt_count, created_at, finished_at)
                            values (:runId, :eventId, 'INITIAL', :status, 'http://localhost:8099/test-only', now(),
                                    :attempts, now(), case when :attempts > 0 then now() end)""")
                    .param("runId", runId)
                    .param("eventId", eventId)
                    .param("status", i == 0 ? "SUCCEEDED" : "QUEUED")
                    .param("attempts", i == 0 ? 2 : 0)
                    .update();
            if (i == 0) {
                db.sql("""
                                insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at,
                                                              finished_at, outcome, error_detail)
                                values (gen_random_uuid(), :runId, 1, now(), now(), 'INTERRUPTED', 'LEASE_EXPIRED')""").param("runId", runId).update();
                db.sql("""
                                insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at,
                                                              finished_at, outcome, status_code, duration_ms,
                                                              response_headers, response_excerpt)
                                values (gen_random_uuid(), :runId, 2, now(), now(), 'SUCCEEDED', 200, 12,
                                        '[["content-type", "text/plain"]]', '\\x6f6b')""").param("runId", runId).update();
            }
        }
    }

    /** Each table's rows as text, in a stable order. */
    private static Map<String, String> rows(JdbcClient db) {
        return TABLES.stream()
                .collect(Collectors.toMap(
                        table -> table,
                        table -> db.sql("select coalesce(string_agg(t::text, '|' order by t::text), '') from " + table
                                        + " t")
                                .query(String.class)
                                .single()));
    }

    /** Each table's columns with their types, nullability and defaults. */
    private static Map<String, String> columns(JdbcClient db, String schema) {
        return TABLES.stream()
                .collect(Collectors.toMap(
                        table -> table,
                        table -> db.sql("""
                                select string_agg(column_name || ' ' || data_type || ' ' || is_nullable || ' '
                                                  || coalesce(column_default, ''), ', ' order by ordinal_position)
                                from information_schema.columns
                                where table_schema = :schema and table_name = :table""")
                                .param("schema", schema)
                                .param("table", table)
                                .query(String.class)
                                .single()));
    }

    private static List<String> appliedVersions(String schema) {
        return List.of(flyway(schema, null).info().applied()).stream()
                .map(MigrationInfo::getVersion)
                .filter(Objects::nonNull) // Flyway's own schema-creation entry has no version
                .map(Object::toString)
                .toList();
    }

    private static Flyway flyway(String schema, @Nullable String target) {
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
