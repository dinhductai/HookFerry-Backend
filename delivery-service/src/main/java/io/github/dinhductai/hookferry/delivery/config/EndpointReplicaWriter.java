package io.github.dinhductai.hookferry.delivery.config;

import io.github.dinhductai.hookferry.delivery.run.CancelReason;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a checked answer to the replica in one transaction. It is its own bean, so that {@link ConfigReconciler}
 * calls it through Spring's transactional proxy: a call from inside the same class would bypass the proxy and run
 * every statement in its own transaction.
 *
 * <p>Since M1-5 an answer carries Management's configuration epoch (TD-18). While it matches the one the replica was
 * built from, only higher versions are applied. When it differs, Management's database was reset or restored and its
 * versions may have started again: every endpoint of the answer is stored whatever its version, and every endpoint
 * the answer no longer has becomes a DELETED tombstone.
 *
 * <p>Every endpoint stored also settles its QUEUED runs in the same transaction (M1-5): all of them are cancelled if
 * the endpoint is no longer ACTIVE, and those whose destination is not the endpoint's destination now are cancelled if
 * it is. A run IN_PROGRESS keeps its lease and finishes its attempt; one with no destination yet takes the new one when
 * it is claimed.
 */
@Service
public class EndpointReplicaWriter {

    private static final Logger log = LoggerFactory.getLogger(EndpointReplicaWriter.class);

    private final EndpointReplicaRepository replica;
    private final DeliveryRunRepository runs;
    private final Clock clock;

    public EndpointReplicaWriter(EndpointReplicaRepository replica, DeliveryRunRepository runs, Clock clock) {
        this.replica = replica;
        this.runs = runs;
        this.clock = clock;
    }

    /**
     * Stores the answer, all or nothing: any failure rolls back every row. Endpoints the answer no longer lists are
     * kept, unless the epoch changed; a deleted endpoint stays as a tombstone.
     *
     * @param epoch the answer's configuration epoch, or {@code null} if it has none, as from a Management older than
     *     M1-5
     * @return how many endpoints were inserted, updated or turned into tombstones
     */
    @Transactional
    public int apply(@Nullable UUID epoch, List<ReplicatedEndpoint> endpoints) {
        // One time for the whole answer: when its versions were applied, not when Management was last asked.
        OffsetDateTime appliedAt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        UUID held = epoch == null ? null : replica.lockEpoch(true).orElse(null);
        // The first epoch a replica sees is adopted as it is: the replica was built from the same database.
        boolean replace = held != null && !held.equals(epoch);
        int applied = 0;
        int cancelled = 0;
        Set<UUID> listed = new HashSet<>();
        for (ReplicatedEndpoint endpoint : endpoints) {
            listed.add(endpoint.endpointId());
            if (replace) {
                replica.upsert(endpoint, appliedAt);
                applied++;
                cancelled += cancelRuns(endpoint, appliedAt);
            } else if (replica.upsertIfNewer(endpoint, appliedAt)) {
                applied++;
                cancelled += cancelRuns(endpoint, appliedAt);
            }
        }
        if (replace) {
            List<UUID> tombstoned = replica.markDeletedExcept(listed, appliedAt);
            applied += tombstoned.size();
            for (UUID endpointId : tombstoned) {
                cancelled += runs.cancelQueuedRuns(endpointId, CancelReason.ENDPOINT_DELETED, appliedAt);
            }
            log.atWarn()
                    .addKeyValue("previousEpoch", held)
                    .addKeyValue("configurationEpoch", epoch)
                    .addKeyValue("receivedEndpoints", endpoints.size())
                    .addKeyValue("tombstonedEndpoints", tombstoned.size())
                    .log("Management's configuration epoch changed; the replica was replaced");
        }
        if (epoch != null && !epoch.equals(held)) {
            replica.saveEpoch(epoch, appliedAt);
        }
        logCancelled(cancelled);
        return applied;
    }

    /** What {@link #applyOne} did. */
    public enum SingleOutcome {
        /** The endpoint was inserted or updated. */
        APPLIED,
        /** The replica already held this version or a newer one. */
        UNCHANGED,
        /** The view comes from another configuration epoch: only a whole list can be applied. */
        OTHER_EPOCH
    }

    /**
     * Stores one endpoint, as fetched after an {@code endpoint.changed} message, if its config_version is higher than
     * the stored one and it comes from the epoch the replica was built from. A replica that holds no epoch yet compares
     * versions only; the next reconciliation records the epoch.
     *
     * @param epoch the view's configuration epoch, or {@code null} if it has none
     */
    @Transactional
    public SingleOutcome applyOne(@Nullable UUID epoch, ReplicatedEndpoint endpoint) {
        UUID held = replica.lockEpoch(false).orElse(null);
        if (held != null && epoch != null && !held.equals(epoch)) {
            return SingleOutcome.OTHER_EPOCH;
        }
        OffsetDateTime appliedAt = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (!replica.upsertIfNewer(endpoint, appliedAt)) {
            return SingleOutcome.UNCHANGED;
        }
        logCancelled(cancelRuns(endpoint, appliedAt));
        return SingleOutcome.APPLIED;
    }

    /** @return how many QUEUED runs of the endpoint were cancelled */
    private int cancelRuns(ReplicatedEndpoint endpoint, OffsetDateTime at) {
        if (endpoint.status() == EndpointStatus.ACTIVE) {
            return runs.cancelQueuedRunsToOtherDestination(endpoint.endpointId(), endpoint.destinationUrl(), at);
        }
        return runs.cancelQueuedRuns(endpoint.endpointId(), CancelReason.forStatus(endpoint.status()), at);
    }

    private static void logCancelled(int cancelled) {
        if (cancelled > 0) {
            log.atInfo().addKeyValue("cancelledRuns", cancelled).log("Queued runs cancelled by endpoint changes");
        }
    }
}
