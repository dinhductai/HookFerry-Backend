package io.github.dinhductai.hookferry.ingestion.config;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a checked answer to the replica in one transaction. It is its own bean, so that {@link ConfigReconciler}
 * calls it through Spring's transactional proxy: a call from inside the same class would bypass the proxy and run
 * every statement in its own transaction.
 */
@Service
public class EndpointReplicaWriter {

    private final EndpointReplicaRepository replica;
    private final Clock clock;

    public EndpointReplicaWriter(EndpointReplicaRepository replica, Clock clock) {
        this.replica = replica;
        this.clock = clock;
    }

    /**
     * Stores each endpoint whose config_version is higher than the stored one, all or nothing: any failure rolls back
     * every row. Endpoints the answer no longer lists are kept, and a deleted endpoint stays as a tombstone.
     *
     * @return how many endpoints were inserted or updated
     * @throws ReplicaConflictException if an endpoint's ingest token hash is held by another endpoint in the replica;
     *     checked before any write
     */
    @Transactional
    public int apply(List<ReplicatedEndpoint> endpoints) {
        for (ReplicatedEndpoint endpoint : endpoints) {
            if (replica.isIngestTokenHashHeldByAnotherEndpoint(endpoint.endpointId(), endpoint.ingestTokenSha256())) {
                throw new ReplicaConflictException("the ingest token hash of endpoint " + endpoint.endpointId()
                        + " is held by another endpoint in the replica");
            }
        }
        // One time for the whole answer: when its versions were applied, not when Management was last asked.
        OffsetDateTime appliedAt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        int applied = 0;
        for (ReplicatedEndpoint endpoint : endpoints) {
            if (replica.upsertIfNewer(endpoint, appliedAt)) {
                applied++;
            }
        }
        return applied;
    }
}
