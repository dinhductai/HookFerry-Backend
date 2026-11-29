package io.github.dinhductai.hookferry.ingestion.config;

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
            insert into endpoint_replica (endpoint_id, ingest_token_sha256, source_type, status, config_version,
                                          synced_at)
            values (:endpointId, :ingestTokenSha256, :sourceType, :status, :configVersion, :syncedAt)
            on conflict (endpoint_id) do update
            set ingest_token_sha256 = excluded.ingest_token_sha256,
                source_type         = excluded.source_type,
                status              = excluded.status,
                config_version      = excluded.config_version,
                synced_at           = excluded.synced_at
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
                        .param("ingestTokenSha256", endpoint.ingestTokenSha256())
                        .param("sourceType", endpoint.sourceType().name())
                        .param("status", endpoint.status().name())
                        .param("configVersion", endpoint.configVersion())
                        .param("syncedAt", syncedAt)
                        .update()
                == 1;
    }

    /**
     * Whether an endpoint other than this one holds this ingest token hash. A caller checks first and refuses a
     * duplicate itself: the unique constraint would refuse it too, but PostgreSQL then quotes the hash in its own
     * server log, in the error's detail.
     */
    public boolean isIngestTokenHashHeldByAnotherEndpoint(UUID endpointId, byte[] ingestTokenSha256) {
        return jdbc.sql("select exists (select 1 from endpoint_replica"
                        + " where ingest_token_sha256 = :ingestTokenSha256 and endpoint_id <> :endpointId)")
                .param("ingestTokenSha256", ingestTokenSha256)
                .param("endpointId", endpointId)
                .query(Boolean.class)
                .single();
    }

    /**
     * The endpoint whose ingest token has this hash, if it is ACTIVE: an unknown token, and a disabled or deleted
     * endpoint, all look the same to the caller (FR-12). The unique index on the hash serves the lookup.
     */
    public Optional<UUID> findActiveEndpointId(byte[] ingestTokenSha256) {
        return jdbc.sql("select endpoint_id from endpoint_replica"
                        + " where ingest_token_sha256 = :ingestTokenSha256 and status = :status")
                .param("ingestTokenSha256", ingestTokenSha256)
                .param("status", EndpointStatus.ACTIVE.name())
                .query(UUID.class)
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
