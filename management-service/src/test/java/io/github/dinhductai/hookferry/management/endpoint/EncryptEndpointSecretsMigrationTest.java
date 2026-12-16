package io.github.dinhductai.hookferry.management.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.management.TestDatabase;
import io.github.dinhductai.hookferry.management.secrets.SecretBox;
import io.github.dinhductai.hookferry.management.security.Sha256;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V5 against endpoints stored in plain text by the earlier versions, as an upgrade finds them. */
@Testcontainers
class EncryptEndpointSecretsMigrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    private final SecretBox box = new SecretBox(new byte[32], new SecureRandom());

    @Test
    void encryptsEveryStoredTokenAndDestinationAndRequiresEncryptedValuesFromThen() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .target("4")
                .load()
                .migrate();
        JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
        UUID projectId = UUID.randomUUID();
        jdbc.sql("insert into project (id, name, version) values (:id, 'P', 1)")
                .param("id", projectId)
                .update();
        Map<UUID, String[]> stored = Map.of(
                UUID.randomUUID(), new String[] {"token-one-0123456789abcdef", "https://a.example/hook?key=one"},
                UUID.randomUUID(), new String[] {"token-two-0123456789abcdef", "https://b.example/services/T/B/x"});
        stored.forEach((id, values) -> jdbc.sql("""
                        insert into endpoint (id, project_id, name, source_type, status, ingest_token,
                                              destination_url, config_version)
                        values (:id, :projectId, 'E', 'GENERIC', 'ACTIVE', :token, :destination, 3)
                        """)
                .param("id", id)
                .param("projectId", projectId)
                .param("token", values[0])
                .param("destination", values[1])
                .update());

        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .javaMigrations(new V5__encrypt_endpoint_secrets(box))
                .load()
                .migrate();

        stored.forEach((id, values) -> {
            Map<String, Object> row = jdbc.sql("select * from endpoint where id = :id")
                    .param("id", id)
                    .query()
                    .singleRow();
            assertThat((String) row.get("ingest_token")).startsWith("hfenc1:");
            assertThat((String) row.get("destination_url")).startsWith("hfenc1:");
            assertThat(box.decrypt((String) row.get("ingest_token"), EndpointRepository.ingestTokenContext(id)))
                    .isEqualTo(values[0]);
            assertThat(box.decrypt((String) row.get("destination_url"), EndpointRepository.destinationContext(id)))
                    .isEqualTo(values[1]);
            assertThat((byte[]) row.get("ingest_token_sha256")).isEqualTo(Sha256.digest(values[0]));
            assertThat((byte[]) row.get("destination_digest")).isEqualTo(box.digest(values[1]));
            assertThat(row.get("config_version")).isEqualTo(3L);
        });
        String dump = jdbc.sql("select string_agg(to_jsonb(endpoint)::text, ' ') from endpoint")
                .query(String.class)
                .single();
        assertThat(dump).doesNotContain("token-one", "token-two", "a.example", "b.example", "key=one");
        assertThat(jdbc.sql("""
                        select conname from pg_constraint
                        where conrelid = 'endpoint'::regclass and contype in ('u', 'c')
                        order by conname
                        """).query(String.class).list())
                .contains(
                        "endpoint_destination_url_encrypted",
                        "endpoint_ingest_token_encrypted",
                        "endpoint_ingest_token_sha256_key")
                .doesNotContain("endpoint_ingest_token_key");
    }
}
