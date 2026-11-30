package io.github.dinhductai.hookferry.delivery.config;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class EndpointReplicaRepository {

    /*
     * One statement per endpoint. The where clause makes the version check part of the write: on conflict, PostgreSQL
     * locks the row and compares against its latest committed version, so an equal or older version never overwrites.
     */
    private static final String UPSERT_IF_NEWER = """
            insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url, config_version,
                                          synced_at)
            values (:endpointId, :projectId, :name, :status, :destinationUrl, :configVersion, :syncedAt)
            on conflict (endpoint_id) do update
            set project_id      = excluded.project_id,
                name            = excluded.name,
                status          = excluded.status,
                destination_url = excluded.destination_url,
                config_version  = excluded.config_version,
                synced_at       = excluded.synced_at
            where excluded.config_version > endpoint_replica.config_version
            """;

    private final JdbcClient jdbc;

    public EndpointReplicaRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Stores the endpoint if the replica does not hold it yet, or holds a lower config_version.
     *
     * @param syncedAt when this version is applied, stored only if it is
     * @return whether the row was inserted or updated
     */
    public boolean upsertIfNewer(ReplicatedEndpoint endpoint, OffsetDateTime syncedAt) {
        return jdbc.sql(UPSERT_IF_NEWER)
                        .param("endpointId", endpoint.endpointId())
                        .param("projectId", endpoint.projectId())
                        .param("name", endpoint.name())
                        .param("status", endpoint.status().name())
                        .param("destinationUrl", endpoint.destinationUrl())
                        .param("configVersion", endpoint.configVersion())
                        .param("syncedAt", syncedAt)
                        .update()
                == 1;
    }

    /**
     * The endpoint's destination URL as the replica holds it, whatever the endpoint's status, if the replica holds the
     * endpoint. The URL may hold credentials: never log it.
     */
    public Optional<String> findDestinationUrl(UUID endpointId) {
        return jdbc.sql("select destination_url from endpoint_replica where endpoint_id = :endpointId")
                .param("endpointId", endpointId)
                .query(String.class)
                .optional();
    }

    /** How many endpoints the replica holds, and when it last applied a version. */
    public ReplicaSummary summary() {
        return jdbc.sql("select count(*) as endpoints, max(synced_at) as last_applied_at from endpoint_replica")
                .query((row, rowNumber) -> new ReplicaSummary(
                        row.getLong("endpoints"), row.getObject("last_applied_at", OffsetDateTime.class)))
                .single();
    }

    /**
     * @param lastAppliedAt {@code null} when the replica is empty
     */
    public record ReplicaSummary(long endpoints, @Nullable OffsetDateTime lastAppliedAt) {

        public boolean isEmpty() {
            return endpoints == 0;
        }
    }
}
