package io.github.dinhductai.hookferry.delivery.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.TestDatabase;
import io.github.dinhductai.hookferry.delivery.TestSecrets;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V7 against destinations stored in plain text by the earlier versions, as an upgrade finds them. */
@Testcontainers
class EncryptDestinationsMigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private static final String DESTINATION = "http://localhost:8099/test-only?token=test-only-credential";

    @Test
    void encryptsTheReplicaAndEveryRunSnapshotAndRequiresEncryptedValuesFromThen() {
        flyway().target("6").load().migrate();
        JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
        UUID endpointId = UUID.randomUUID();
        jdbc.sql("""
                        insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url,
                                                      config_version, synced_at)
                        values (:endpointId, gen_random_uuid(), 'test-only', 'ACTIVE', :destination, 3, now())""")
                .param("endpointId", endpointId)
                .param("destination", DESTINATION)
                .update();
        UUID snapshot = UUID.randomUUID();
        UUID waiting = UUID.randomUUID();
        insertRun(jdbc, snapshot, insertEvent(jdbc, endpointId), DESTINATION);
        insertRun(jdbc, waiting, insertEvent(jdbc, endpointId), null);

        flyway().javaMigrations(new V7__encrypt_destinations(TestSecrets.BOX))
                .load()
                .migrate();

        Map<String, Object> replica =
                jdbc.sql("select * from endpoint_replica").query().singleRow();
        assertThat(TestSecrets.readReplicaDestination(endpointId, (String) replica.get("destination_url")))
                .isEqualTo(DESTINATION);
        assertThat((byte[]) replica.get("destination_digest")).isEqualTo(TestSecrets.digest(DESTINATION));
        Map<String, Object> run = runRow(jdbc, snapshot);
        assertThat(TestSecrets.readRunDestination(snapshot, (String) run.get("destination_url")))
                .isEqualTo(DESTINATION);
        assertThat((byte[]) run.get("destination_digest")).isEqualTo(TestSecrets.digest(DESTINATION));
        assertThat(runRow(jdbc, waiting))
                .containsEntry("destination_url", null)
                .containsEntry("destination_digest", null);
        assertThat(jdbc.sql("""
                        select (select string_agg(to_jsonb(e)::text, ' ') from endpoint_replica e)
                               || (select string_agg(to_jsonb(r)::text, ' ') from delivery_run r)""").query(String.class).single()).doesNotContain("localhost", "test-only-credential");

        UUID another = insertEvent(jdbc, endpointId);
        assertThatThrownBy(() -> insertRun(jdbc, UUID.randomUUID(), another, DESTINATION))
                .as("a plain snapshot")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("update endpoint_replica set destination_url = :destination")
                        .param("destination", DESTINATION)
                        .update())
                .as("a plain replica destination")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private static UUID insertEvent(JdbcClient jdbc, UUID endpointId) {
        UUID eventId = UUID.randomUUID();
        jdbc.sql("""
                        insert into event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string,
                                           headers, content_type, body, body_size, body_sha256)
                        values (:eventId, :endpointId, now(), 'test-correlation_v7', '2001:db8::7', null,
                                '[]', null, '\\x7b7d', 2, sha256('\\x7b7d'))""").param("eventId", eventId).param("endpointId", endpointId).update();
        return eventId;
    }

    private static void insertRun(JdbcClient jdbc, UUID runId, UUID eventId, @Nullable String destination) {
        jdbc.sql("""
                        insert into delivery_run (run_id, event_id, kind, status, destination_url, next_attempt_at,
                                                  created_at)
                        values (:runId, :eventId, 'INITIAL', 'QUEUED', :destination, now(), now())""")
                .param("runId", runId)
                .param("eventId", eventId)
                .param("destination", destination)
                .update();
    }

    private static Map<String, Object> runRow(JdbcClient jdbc, UUID runId) {
        return jdbc.sql("select destination_url, destination_digest from delivery_run where run_id = :runId")
                .param("runId", runId)
                .query()
                .singleRow();
    }

    private static org.flywaydb.core.api.configuration.FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
    }
}
