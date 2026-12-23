package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.config.DeliverySettings;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository.Routing;
import io.github.dinhductai.hookferry.delivery.config.EndpointStatus;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.CurrentRun;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.DueRun;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.EventContent;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.ExpiredRun;
import io.github.dinhductai.hookferry.delivery.dispatch.RetryPolicy.Decision;
import io.github.dinhductai.hookferry.delivery.run.CancelReason;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The dispatcher's three short transactions: claiming a run, recording its attempt, and recovering expired leases.
 * None of them makes a network call; the HTTP request runs between the claim and the record, with no transaction,
 * connection or lock held.
 *
 * <p>Every time comes from the service's {@link Clock}: the claim's lease, its expiry check and recovery, and the
 * deferral of a run without a destination, exactly as S7 dates a new run. One Delivery runs per database (V1), so
 * one clock decides.
 */
@Service
public class RunDispatchStore {

    /** Expired runs recovered per transaction; recovery repeats until fewer are left. */
    static final int RECOVERY_BATCH = 100;

    /** A run interrupted this often ends FAILED, so a run that stops Delivery every time cannot do so for ever. */
    static final int MAX_INTERRUPTIONS = 10;

    /** How long after its creation a run whose endpoint the replica still lacks is given up (TD-38). */
    static final Duration UNKNOWN_ENDPOINT_EXPIRY = Duration.ofHours(24);

    private final DispatchRepository runs;
    private final EndpointReplicaRepository replica;
    private final RetryPolicy retries;
    private final Clock clock;
    private final Duration lease;
    private final Duration missingDestinationDelay;

    RunDispatchStore(
            DispatchRepository runs,
            EndpointReplicaRepository replica,
            RetryPolicy retries,
            Clock clock,
            DispatcherProperties properties) {
        this.runs = runs;
        this.replica = replica;
        this.retries = retries;
        this.clock = clock;
        this.lease = properties.lease();
        this.missingDestinationDelay = properties.missingDestinationDelay();
    }

    /**
     * Claims the earliest due run whose endpoint has a free place, one claim at a time (M2-2, ADR 0016): marks it IN_PROGRESS with a lease, counts the
     * attempt and inserts its row, all in one transaction that commits before anything is sent. A run created
     * without a destination takes it from the replica now; if the replica still lacks the endpoint, the run waits
     * {@code missing-destination-delay} with no attempt, and is cancelled a day after its creation.
     */
    @Transactional
    public Claim claimNext() {
        runs.lockClaims();
        OffsetDateTime now = OffsetDateTime.now(clock);
        Optional<DueRun> due = runs.lockNextDue(now);
        if (due.isEmpty()) {
            return new Claim.None();
        }
        DueRun run = due.get();
        String destination = run.destinationUrl();
        Optional<Routing> routing = replica.findRouting(run.endpointId());
        // M1-5: the replica's writer cancels these runs too; this catches a change applied after the run was created
        // from an older replica row, or one that commits while the run is being selected.
        CancelReason cancel = cancelReason(destination, routing);
        if (cancel == null
                && destination == null
                && routing.isEmpty()
                && !run.createdAt().plus(UNKNOWN_ENDPOINT_EXPIRY).isAfter(now)) {
            cancel = CancelReason.ENDPOINT_UNKNOWN;
        }
        if (cancel != null) {
            runs.cancel(run.runId(), cancel, now);
            return new Claim.Cancelled(run.runId(), run.eventId(), run.correlationId(), cancel);
        }
        if (destination == null) {
            if (routing.isEmpty()) {
                runs.defer(run.runId(), now.plus(missingDestinationDelay));
                return new Claim.Deferred(run.runId(), run.eventId(), run.correlationId(), missingDestinationDelay);
            }
            destination = routing.get().destinationUrl();
            runs.setDestination(run.runId(), destination);
        }
        int attemptNumber = runs.startAttempt(run.runId(), now.plus(lease));
        runs.insertAttempt(UUID.randomUUID(), run.runId(), attemptNumber, now);
        EventContent content = runs.findContent(run.eventId());
        return new Claim.Started(new ClaimedAttempt(
                run.runId(),
                run.eventId(),
                run.kind(),
                attemptNumber,
                destination,
                run.correlationId(),
                content.headers(),
                content.body(),
                Duration.ofSeconds(settings(routing).timeoutSeconds())));
    }

    /**
     * Why the run must not be sent, or {@code null} if it may: its endpoint is no longer ACTIVE, or its destination is
     * no longer the endpoint's. A run the replica knows nothing of keeps its own destination, if it has one.
     */
    private static @Nullable CancelReason cancelReason(@Nullable String destination, Optional<Routing> routing) {
        if (routing.isEmpty()) {
            return null;
        }
        Routing endpoint = routing.get();
        if (endpoint.status() != EndpointStatus.ACTIVE) {
            return CancelReason.forStatus(endpoint.status());
        }
        if (destination != null && !destination.equals(endpoint.destinationUrl())) {
            return CancelReason.DESTINATION_CHANGED;
        }
        return null;
    }

    /** The endpoint's settings now, or the defaults while the replica does not hold it. */
    private static DeliverySettings settings(Optional<Routing> routing) {
        return routing.map(Routing::delivery).orElse(DeliverySettings.DEFAULT);
    }

    /**
     * Records the attempt's outcome and what becomes of its run, in one transaction: finished, or queued again for a
     * retry, as the endpoint's number of attempts allows now. A run whose endpoint changed during the attempt is cancelled instead of waiting for a retry that would
     * never be sent. Nothing changes if the run is no longer IN_PROGRESS with this attempt: recovery interrupted it,
     * perhaps already starting another.
     */
    @Transactional
    public Recorded record(ClaimedAttempt attempt, AttemptResult result) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        Optional<CurrentRun> current = runs.lockCurrent(attempt.runId(), attempt.attemptNumber());
        if (current.isEmpty()) {
            return Recorded.STALE;
        }
        CurrentRun run = current.get();
        runs.finishAttempt(attempt.runId(), attempt.attemptNumber(), result, now);
        Optional<Routing> routing = replica.findRouting(run.endpointId());
        int maxAttempts = settings(routing).maxAttempts();
        return switch (retries.after(
                result, run.attemptsUsed(), maxAttempts, run.firstStartedAt().toInstant(), now.toInstant())) {
            case Decision.Finish finish -> {
                runs.finishRun(attempt.runId(), attempt.attemptNumber(), finish.status(), now);
                yield Recorded.valueOf(finish.status());
            }
            case Decision.RetryAt retry -> {
                runs.requeue(
                        attempt.runId(), attempt.attemptNumber(), retry.time().atOffset(ZoneOffset.UTC));
                CancelReason cancel = cancelReason(attempt.destinationUrl(), routing);
                if (cancel != null) {
                    runs.cancel(attempt.runId(), cancel, now);
                    yield Recorded.CANCELLED;
                }
                yield Recorded.RETRYING;
            }
        };
    }

    /**
     * Interrupts the unfinished attempt of up to {@value #RECOVERY_BATCH} runs whose lease has expired, and queues
     * those runs again, due at once, in one transaction; a run interrupted {@value #MAX_INTERRUPTIONS} times ends
     * FAILED instead. Runs being recorded or recovered elsewhere at the same time
     * are skipped, so each run is recovered once.
     *
     * @return the runs recovered or given up; as many as the batch means more may be left
     */
    @Transactional
    public List<ExpiredRun> recoverExpired() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<ExpiredRun> expired = runs.lockExpired(now, RECOVERY_BATCH);
        List<ExpiredRun> recovered = new ArrayList<>(expired.size());
        for (ExpiredRun run : expired) {
            runs.interruptAttempt(run.runId(), run.attemptNumber(), now);
            runs.countInterruption(run.runId());
            if (run.gaveUp()) {
                runs.finishRun(run.runId(), run.attemptNumber(), "FAILED", now);
            } else {
                runs.requeue(run.runId(), run.attemptNumber(), now);
            }
            recovered.add(run);
        }
        return List.copyOf(recovered);
    }

    /** What {@link #claimNext} found. */
    public sealed interface Claim permits Claim.None, Claim.Deferred, Claim.Cancelled, Claim.Started {

        /** No run is due. */
        record None() implements Claim {}

        /** A due run still has no destination; it waits, with no attempt counted. */
        record Deferred(UUID runId, UUID eventId, String correlationId, Duration retryIn) implements Claim {}

        /** A due run was cancelled instead, since its endpoint changed (M1-5); nothing is sent. */
        record Cancelled(UUID runId, UUID eventId, String correlationId, CancelReason reason) implements Claim {}

        /** An attempt was started and committed; send it, then record it. */
        record Started(ClaimedAttempt attempt) implements Claim {}
    }

    /** What {@link #record} did. */
    public enum Recorded {
        /** The attempt is stored, and its run ended with this status. */
        SUCCEEDED,
        FAILED,
        EXHAUSTED,
        /** The attempt is stored, and its run is queued again for a later attempt. */
        RETRYING,
        /** The attempt is stored; its run would be retried, but its endpoint changed meanwhile. */
        CANCELLED,
        /** The run had moved on; the result was discarded. */
        STALE
    }
}
