package io.github.dinhductai.hookferry.delivery.config;

import io.github.dinhductai.hookferry.delivery.secrets.DestinationContexts;
import io.github.dinhductai.hookferry.delivery.secrets.SecretBox;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Delivery's copy of the endpoints. The destination is stored encrypted with the installation key (M1-8, ADR 0014),
 * bound to its row, beside its keyed digest; this repository encrypts it on every write and decrypts it on every read.
 */
@Repository
public class EndpointReplicaRepository {

    /*
     * One statement per endpoint. The where clause makes the version check part of the write: on conflict, PostgreSQL
     * locks the row and compares against its latest committed version, so an equal or older version never overwrites.
     */
    private static final String UPSERT_IF_NEWER = """
            insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url, destination_digest,
                                          max_attempts, timeout_seconds, max_concurrent_attempts, config_version,
                                          synced_at)
            values (:endpointId, :projectId, :name, :status, :destinationUrl, :destinationDigest, :maxAttempts,
                    :timeoutSeconds, :maxConcurrentAttempts, :configVersion, :syncedAt)
            on conflict (endpoint_id) do update
            set project_id         = excluded.project_id,
                name               = excluded.name,
                status             = excluded.status,
                destination_url    = excluded.destination_url,
                destination_digest = excluded.destination_digest,
                max_attempts            = excluded.max_attempts,
                timeout_seconds         = excluded.timeout_seconds,
                max_concurrent_attempts = excluded.max_concurrent_attempts,
                config_version     = excluded.config_version,
                synced_at          = excluded.synced_at
            where excluded.config_version > endpoint_replica.config_version
            """;

    /** As {@link #UPSERT_IF_NEWER}, whatever the stored version: for a replica rebuilt from a new epoch. */
    private static final String UPSERT =
            UPSERT_IF_NEWER.replace("where excluded.config_version > endpoint_replica.config_version", "");

    private final JdbcClient jdbc;
    private final SecretBox secretBox;

    public EndpointReplicaRepository(JdbcClient jdbc, SecretBox secretBox) {
        this.jdbc = jdbc;
        this.secretBox = secretBox;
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
                        .param(
                                "destinationUrl",
                                secretBox.encrypt(
                                        endpoint.destinationUrl(), DestinationContexts.replica(endpoint.endpointId())))
                        .param("destinationDigest", secretBox.digest(endpoint.destinationUrl()))
                        .param("maxAttempts", endpoint.delivery().maxAttempts())
                        .param("timeoutSeconds", endpoint.delivery().timeoutSeconds())
                        .param("maxConcurrentAttempts", endpoint.delivery().maxConcurrentAttempts())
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
                .optional()
                .map(stored -> secretBox.decrypt(stored, DestinationContexts.replica(endpointId)));
    }

    /**
     * The endpoint's status, destination and delivery settings as the replica holds them, if it holds the endpoint. The URL may hold
     * credentials: never log it.
     */
    public Optional<Routing> findRouting(UUID endpointId) {
        return jdbc.sql("""
                        select status, destination_url, max_attempts, timeout_seconds, max_concurrent_attempts
                        from endpoint_replica where endpoint_id = :endpointId""")
                .param("endpointId", endpointId)
                .query((row, rowNumber) -> new Routing(
                        EndpointStatus.valueOf(row.getString("status")),
                        secretBox.decrypt(row.getString("destination_url"), DestinationContexts.replica(endpointId)),
                        new DeliverySettings(
                                row.getInt("max_attempts"),
                                row.getInt("timeout_seconds"),
                                row.getInt("max_concurrent_attempts"))))
                .optional();
    }

    /** Where an endpoint's runs go, whether they go at all, and how. */
    public record Routing(EndpointStatus status, String destinationUrl, DeliverySettings delivery) {

        @Override
        public String toString() {
            return "Routing[status=" + status + ", destinationUrl=***, delivery=" + delivery + "]";
        }
    }

    /** Stores the endpoint whatever version the replica holds: only when the configuration epoch changed. */
    public void upsert(ReplicatedEndpoint endpoint, OffsetDateTime syncedAt) {
        jdbc.sql(UPSERT)
                .param("endpointId", endpoint.endpointId())
                .param("projectId", endpoint.projectId())
                .param("name", endpoint.name())
                .param("status", endpoint.status().name())
                .param(
                        "destinationUrl",
                        secretBox.encrypt(
                                endpoint.destinationUrl(), DestinationContexts.replica(endpoint.endpointId())))
                .param("destinationDigest", secretBox.digest(endpoint.destinationUrl()))
                .param("maxAttempts", endpoint.delivery().maxAttempts())
                .param("timeoutSeconds", endpoint.delivery().timeoutSeconds())
                .param("maxConcurrentAttempts", endpoint.delivery().maxConcurrentAttempts())
                .param("configVersion", endpoint.configVersion())
                .param("syncedAt", syncedAt)
                .update();
    }

    /**
     * Turns every endpoint that is not in {@code keep} into a DELETED tombstone: Management no longer has it. For a
     * replica rebuilt from a new configuration epoch only, so every tombstone, old or new, gets config_version 0: its
     * version counted in the old epoch, and an endpoint Management lists again in the new one (the development seed,
     * written once its database exists; a restored backup) must win at any version of that epoch.
     *
     * @return the endpoints that changed
     */
    public List<UUID> markDeletedExcept(Set<UUID> keep, OffsetDateTime syncedAt) {
        String others = keep.isEmpty() ? "" : " and endpoint_id not in (:keep)";
        tombstoneStatement(
                        "update endpoint_replica set config_version = 0, synced_at = :syncedAt"
                                + " where status = 'DELETED' and config_version <> 0" + others,
                        keep,
                        syncedAt)
                .update();
        return tombstoneStatement(
                        "update endpoint_replica set status = 'DELETED', config_version = 0,"
                                + " synced_at = :syncedAt where status <> 'DELETED'" + others
                                + " returning endpoint_id",
                        keep,
                        syncedAt)
                .query(UUID.class)
                .list();
    }

    private JdbcClient.StatementSpec tombstoneStatement(String sql, Set<UUID> keep, OffsetDateTime syncedAt) {
        JdbcClient.StatementSpec statement = jdbc.sql(sql).param("syncedAt", syncedAt);
        return keep.isEmpty() ? statement : statement.param("keep", keep);
    }

    /**
     * The configuration epoch the replica was built from, if it has seen one, locked until the transaction ends: a
     * reconciliation that replaces the replica waits for single changes in flight, and they wait for it.
     *
     * @param exclusive {@code true} to replace the replica, {@code false} to apply a single change
     */
    public Optional<UUID> lockEpoch(boolean exclusive) {
        return jdbc.sql("select epoch from config_epoch for " + (exclusive ? "update" : "share"))
                .query(UUID.class)
                .optional();
    }

    public void saveEpoch(UUID epoch, OffsetDateTime recordedAt) {
        jdbc.sql("""
                        insert into config_epoch (epoch, recorded_at) values (:epoch, :recordedAt)
                        on conflict (singleton) do update set epoch = excluded.epoch, recorded_at = excluded.recorded_at
                        """).param("epoch", epoch).param("recordedAt", recordedAt).update();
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
