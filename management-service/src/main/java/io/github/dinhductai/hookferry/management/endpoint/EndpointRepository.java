package io.github.dinhductai.hookferry.management.endpoint;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class EndpointRepository {

    private static final String SELECT_ENDPOINT = """
            select id, project_id, name, source_type, status, ingest_token, destination_url, config_version
            from endpoint
            """;

    /*
     * One statement, so concurrent starts cannot both raise the version: on conflict, PostgreSQL locks the row and
     * compares against its latest committed values.
     */
    private static final String UPSERT_ENDPOINT = """
            insert into endpoint (id, project_id, name, source_type, status, ingest_token, destination_url,
                                  config_version)
            values (:id, :projectId, :name, :sourceType, :status, :ingestToken, :destinationUrl, 1)
            on conflict (id) do update
            set project_id      = excluded.project_id,
                name            = excluded.name,
                source_type     = excluded.source_type,
                status          = excluded.status,
                ingest_token    = excluded.ingest_token,
                destination_url = excluded.destination_url,
                config_version  = endpoint.config_version + 1,
                updated_at      = now()
            where (endpoint.project_id, endpoint.name, endpoint.source_type, endpoint.status,
                   endpoint.ingest_token, endpoint.destination_url)
                  is distinct from
                  (excluded.project_id, excluded.name, excluded.source_type, excluded.status,
                   excluded.ingest_token, excluded.destination_url)
            returning config_version
            """;

    private final JdbcClient jdbc;

    public EndpointRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Every endpoint, deleted ones included, ordered by ID. */
    public List<Endpoint> findAll() {
        return jdbc.sql(SELECT_ENDPOINT + "order by id")
                .query(EndpointRepository::mapEndpoint)
                .list();
    }

    public Optional<Endpoint> findById(UUID id) {
        return jdbc.sql(SELECT_ENDPOINT + "where id = :id")
                .param("id", id)
                .query(EndpointRepository::mapEndpoint)
                .optional();
    }

    /**
     * Whether an endpoint other than this one has this ingest token. A caller checks first and refuses a duplicate
     * itself: the unique constraint would refuse it too, but PostgreSQL then quotes the token in its own server log,
     * in the error's detail.
     */
    public boolean isIngestTokenUsedByAnotherEndpoint(UUID endpointId, String ingestToken) {
        return jdbc.sql("select exists (select 1 from endpoint where ingest_token = :ingestToken and id <> :id)")
                .param("ingestToken", ingestToken)
                .param("id", endpointId)
                .query(Boolean.class)
                .single();
    }

    /**
     * Stores the endpoint: a new one gets config_version 1; an existing one is updated, and its config_version raised
     * by 1, only if a value differs.
     *
     * @return the stored config_version if the endpoint was created or changed; empty if it already matched
     */
    public OptionalLong upsert(EndpointSettings settings) {
        return jdbc.sql(UPSERT_ENDPOINT)
                .param("id", settings.id())
                .param("projectId", settings.projectId())
                .param("name", settings.name())
                .param("sourceType", settings.sourceType().name())
                .param("status", settings.status().name())
                .param("ingestToken", settings.ingestToken())
                .param("destinationUrl", settings.destinationUrl())
                .query(Long.class)
                .optional()
                .map(OptionalLong::of)
                .orElseGet(OptionalLong::empty);
    }

    /** The project's endpoints that are not deleted, by name, then ID. */
    public List<Endpoint> findLiveInProject(UUID projectId) {
        return jdbc.sql(SELECT_ENDPOINT
                        + "where project_id = :projectId and status <> 'DELETED' order by lower(name), id")
                .param("projectId", projectId)
                .query(EndpointRepository::mapEndpoint)
                .list();
    }

    /** Creates an endpoint at config_version 1. */
    public Endpoint insert(EndpointSettings settings) {
        return jdbc.sql("""
                        insert into endpoint (id, project_id, name, source_type, status, ingest_token, destination_url,
                                              config_version)
                        values (:id, :projectId, :name, :sourceType, :status, :ingestToken, :destinationUrl, 1)
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  config_version
                        """)
                .param("id", settings.id())
                .param("projectId", settings.projectId())
                .param("name", settings.name())
                .param("sourceType", settings.sourceType().name())
                .param("status", settings.status().name())
                .param("ingestToken", settings.ingestToken())
                .param("destinationUrl", settings.destinationUrl())
                .query(EndpointRepository::mapEndpoint)
                .single();
    }

    /**
     * Replaces the endpoint's settings if it is still at {@code expectedVersion} and not deleted, raising its
     * config_version by 1. Its project and source type never change.
     *
     * @return the stored endpoint; empty if it does not exist, was deleted, or is at another version
     */
    public Optional<Endpoint> update(EndpointSettings settings, long expectedVersion) {
        return jdbc.sql("""
                        update endpoint
                        set name = :name, status = :status, ingest_token = :ingestToken,
                            destination_url = :destinationUrl, config_version = config_version + 1, updated_at = now()
                        where id = :id and config_version = :expectedVersion and status <> 'DELETED'
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  config_version
                        """)
                .param("id", settings.id())
                .param("expectedVersion", expectedVersion)
                .param("name", settings.name())
                .param("status", settings.status().name())
                .param("ingestToken", settings.ingestToken())
                .param("destinationUrl", settings.destinationUrl())
                .query(EndpointRepository::mapEndpoint)
                .optional();
    }

    /**
     * Turns every endpoint of the project that is not deleted yet into a tombstone, raising each one's version, so the
     * services' copies learn of it. The ingest tokens stay, so no other endpoint can take one.
     *
     * @return the endpoints deleted, with their new versions
     */
    public List<Endpoint> markAllDeletedInProject(UUID projectId) {
        return jdbc.sql("""
                        update endpoint
                        set status = 'DELETED', config_version = config_version + 1, updated_at = now()
                        where project_id = :projectId and status <> 'DELETED'
                        returning id, project_id, name, source_type, status, ingest_token, destination_url,
                                  config_version
                        """)
                .param("projectId", projectId)
                .query(EndpointRepository::mapEndpoint)
                .list();
    }

    private static Endpoint mapEndpoint(ResultSet row, int rowNumber) throws SQLException {
        return new Endpoint(
                row.getObject("id", UUID.class),
                row.getObject("project_id", UUID.class),
                row.getString("name"),
                SourceType.valueOf(row.getString("source_type")),
                EndpointStatus.valueOf(row.getString("status")),
                row.getString("ingest_token"),
                row.getString("destination_url"),
                row.getLong("config_version"));
    }
}
