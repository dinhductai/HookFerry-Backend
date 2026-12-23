package io.github.dinhductai.hookferry.management.endpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.management.TestDatabase;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The V1 schema and the repositories, against the application's Flyway migration on a real PostgreSQL. */
@SpringBootTest
@Testcontainers
class EndpointRepositoryIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    @Autowired
    private EndpointRepository endpoints;

    @Autowired
    private ProjectRepository projects;

    @Autowired
    private JdbcClient jdbc;

    private final UUID projectId = UUID.randomUUID();

    @BeforeEach
    void createProject() {
        projects.insertIfAbsent(projectId, "Test project");
    }

    @Test
    void migrationCreatesTheApprovedTables() {
        List<String> columns = jdbc.sql("""
                        select table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable
                        from information_schema.columns
                        where table_schema = 'public' and table_name in ('project', 'endpoint')
                        order by table_name, ordinal_position
                        """).query(String.class).list();

        assertThat(columns)
                .containsExactly(
                        "endpoint.id uuid NO",
                        "endpoint.project_id uuid NO",
                        "endpoint.name character varying NO",
                        "endpoint.source_type character varying NO",
                        "endpoint.status character varying NO",
                        "endpoint.ingest_token text NO",
                        "endpoint.destination_url text NO",
                        "endpoint.config_version bigint NO",
                        "endpoint.created_at timestamp with time zone NO",
                        "endpoint.updated_at timestamp with time zone NO",
                        "endpoint.ingest_token_sha256 bytea NO",
                        "endpoint.destination_digest bytea NO",
                        "endpoint.max_attempts smallint NO",
                        "endpoint.timeout_seconds smallint NO",
                        "endpoint.max_concurrent_attempts smallint NO",
                        "project.id uuid NO",
                        "project.name character varying NO",
                        "project.created_at timestamp with time zone NO",
                        "project.version bigint NO",
                        "project.deleted boolean NO",
                        "project.updated_at timestamp with time zone NO");
        assertThat(jdbc.sql("select version from flyway_schema_history where success")
                        .query(String.class)
                        .list())
                .containsExactly("1", "2", "3", "4", "5", "6");
    }

    @Test
    void createsANewEndpointAtVersionOne() {
        EndpointSettings settings = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook");

        var storedVersion = endpoints.upsert(settings);

        assertThat(storedVersion).hasValue(1);
        assertThat(endpoints.findById(settings.id()))
                .hasValue(new Endpoint(
                        settings.id(),
                        projectId,
                        settings.name(),
                        SourceType.GENERIC,
                        EndpointStatus.ACTIVE,
                        settings.ingestToken(),
                        "http://localhost:8099/hook",
                        DeliverySettings.DEFAULT,
                        1));
    }

    @Test
    void changesNothingWhenEveryValueMatches() {
        EndpointSettings settings = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook");
        endpoints.upsert(settings);
        String before = row(settings.id());

        var storedVersion = endpoints.upsert(settings);

        assertThat(storedVersion).isEmpty();
        assertThat(row(settings.id())).isEqualTo(before);
    }

    @Test
    void storesTheTokenAndTheDestinationOnlyEncryptedBesidesTheirDigests() {
        EndpointSettings settings = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook?key=a-credential");
        endpoints.upsert(settings);

        String stored = jdbc.sql("select to_jsonb(endpoint)::text from endpoint where id = :id")
                .param("id", settings.id())
                .query(String.class)
                .single();

        assertThat(stored)
                .doesNotContain(settings.ingestToken())
                .doesNotContain("a-credential")
                .doesNotContain("localhost")
                .contains("\"ingest_token\": \"hfenc1:")
                .contains("\"destination_url\": \"hfenc1:");
    }

    @Test
    void refusesAPlainTokenOrDestinationInTheTable() {
        assertThatThrownBy(() -> insertRaw("GENERIC", "ACTIVE", newToken(), "hfenc1:x"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertRaw("GENERIC", "ACTIVE", "hfenc1:x", "http://localhost:8099/hook"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void raisesTheVersionByOneForEachChange() {
        EndpointSettings original = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook");
        EndpointSettings newDestination = withDestination(original, "http://localhost:8099/other");
        EndpointSettings disabled = withStatus(newDestination, EndpointStatus.DISABLED);
        endpoints.upsert(original);

        var afterDestinationChange = endpoints.upsert(newDestination);
        var afterStatusChange = endpoints.upsert(disabled);

        assertThat(afterDestinationChange).hasValue(2);
        assertThat(afterStatusChange).hasValue(3);
        assertThat(endpoints.findById(original.id()))
                .hasValueSatisfying(
                        endpoint -> assertThat(endpoint.configVersion()).isEqualTo(3));
    }

    @Test
    void listsEveryEndpointByIdIncludingDeletedOnes() {
        EndpointSettings active = settings(EndpointStatus.ACTIVE, "http://localhost:8099/a");
        EndpointSettings deleted = settings(EndpointStatus.DELETED, "http://localhost:8099/b");
        endpoints.upsert(active);
        endpoints.upsert(deleted);

        List<Endpoint> listed = endpoints.findAll();

        assertThat(listed).extracting(Endpoint::id).contains(active.id(), deleted.id());
        assertThat(listed).extracting(Endpoint::id).isSortedAccordingTo(EndpointRepositoryIntegrationTest::inSqlOrder);
    }

    @Test
    void findsNothingForAnUnknownId() {
        assertThat(endpoints.findById(UUID.randomUUID())).isEmpty();
    }

    @Test
    void rejectsAnIngestTokenThatAnotherEndpointUses() {
        EndpointSettings first = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook");
        endpoints.upsert(first);
        EndpointSettings second = new EndpointSettings(
                UUID.randomUUID(),
                projectId,
                "Second",
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                first.ingestToken(),
                "http://localhost:8099/hook");

        assertThatThrownBy(() -> endpoints.upsert(second)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void tellsWhetherAnotherEndpointUsesAnIngestToken() {
        EndpointSettings stored = settings(EndpointStatus.ACTIVE, "http://localhost:8099/hook");
        endpoints.upsert(stored);

        boolean usedByAnother = endpoints.isIngestTokenUsedByAnotherEndpoint(UUID.randomUUID(), stored.ingestToken());
        boolean usedByItself = endpoints.isIngestTokenUsedByAnotherEndpoint(stored.id(), stored.ingestToken());
        boolean unused = endpoints.isIngestTokenUsedByAnotherEndpoint(stored.id(), newToken());

        assertThat(usedByAnother).isTrue();
        assertThat(usedByItself).isFalse();
        assertThat(unused).isFalse();
    }

    @Test
    void rejectsAnEndpointWithoutItsProject() {
        EndpointSettings orphan = new EndpointSettings(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "Orphan",
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                newToken(),
                "http://localhost:8099/hook");

        assertThatThrownBy(() -> endpoints.upsert(orphan)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsSourceTypesAndStatusesOutsideTheSchema() {
        // The control row is accepted, so the refusals below are the schema's checks, not missing values.
        UUID accepted = insertRaw("GENERIC", "ACTIVE", "hfenc1:x", "hfenc1:y");
        jdbc.sql("delete from endpoint where id = :id").param("id", accepted).update();

        assertThatThrownBy(() -> insertRaw("GITHUB", "ACTIVE", "hfenc1:x", "hfenc1:y"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> insertRaw("GENERIC", "PAUSED", "hfenc1:x", "hfenc1:y"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private EndpointSettings settings(EndpointStatus status, String destination) {
        return new EndpointSettings(
                UUID.randomUUID(), projectId, "Test endpoint", SourceType.GENERIC, status, newToken(), destination);
    }

    private static EndpointSettings withDestination(EndpointSettings settings, String destination) {
        return new EndpointSettings(
                settings.id(),
                settings.projectId(),
                settings.name(),
                settings.sourceType(),
                settings.status(),
                settings.ingestToken(),
                destination);
    }

    private static EndpointSettings withStatus(EndpointSettings settings, EndpointStatus status) {
        return new EndpointSettings(
                settings.id(),
                settings.projectId(),
                settings.name(),
                settings.sourceType(),
                status,
                settings.ingestToken(),
                settings.destinationUrl());
    }

    /** PostgreSQL orders uuid values by their bytes, which is the order of their text form. */
    private static int inSqlOrder(UUID left, UUID right) {
        return left.toString().compareTo(right.toString());
    }

    /** The row as JSON text, so its bytea columns compare by value. */
    private String row(UUID id) {
        return jdbc.sql("select to_jsonb(endpoint)::text from endpoint where id = :id")
                .param("id", id)
                .query(String.class)
                .single();
    }

    /** Inserts a row as it is, with a random token digest and destination digest. */
    private UUID insertRaw(String sourceType, String status, String ingestToken, String destinationUrl) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        insert into endpoint (id, project_id, name, source_type, status, ingest_token,
                                              ingest_token_sha256, destination_url, destination_digest, config_version)
                        values (:id, :projectId, 'Raw', :sourceType, :status, :token, :tokenSha256, :destination,
                                :digest, 1)
                        """)
                .param("id", id)
                .param("projectId", projectId)
                .param("sourceType", sourceType)
                .param("status", status)
                .param("token", ingestToken)
                .param("tokenSha256", UUID.randomUUID().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .param("destination", destinationUrl)
                .param("digest", new byte[32])
                .update();
        return id;
    }

    private static String newToken() {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
    }
}
