package io.github.dinhductai.hookferry.delivery.query;

import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredAttempt;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredEvent;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredRun;
import io.github.dinhductai.hookferry.delivery.query.EventQueryStore.EventSnapshot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * The query API's answers. The store's transaction has ended before anything here runs: masking the headers and the
 * query string and encoding the bytes use detached records, with no connection held.
 */
@Service
public class EventQueries {

    private final EventQueryStore store;
    private final Set<String> listedHeaders;

    EventQueries(EventQueryStore store, QueryProperties properties) {
        this.store = store;
        this.listedHeaders = properties.maskedHeaderNames();
    }

    /** A page of events, read with one event more than asked for, which tells whether an older page exists. */
    EventList page(int limit, @Nullable EventCursor before) {
        List<EventSummary> read = before == null ? store.latest(limit + 1) : store.before(before, limit + 1);
        if (read.size() <= limit) {
            return new EventList(read, null);
        }
        List<EventSummary> page = List.copyOf(read.subList(0, limit));
        return new EventList(page, EventCursor.after(page.getLast()).encode());
    }

    public Optional<EventDetail> detail(UUID eventId) {
        return store.snapshot(eventId).map(snapshot -> detailOf(snapshot, listedHeaders));
    }

    /** The values {@link #detail} masks, unmasked (FR-50): the caller logs who asked. */
    public Optional<RevealedEvent> reveal(UUID eventId) {
        return store.snapshot(eventId).map(EventQueries::revealedOf);
    }

    static RevealedEvent revealedOf(EventSnapshot snapshot) {
        List<RevealedEvent.RevealedAttempt> attempts = new ArrayList<>();
        for (StoredAttempt attempt : snapshot.attempts()) {
            List<List<String>> responseHeaders = attempt.responseHeaders();
            if (responseHeaders != null) {
                attempts.add(new RevealedEvent.RevealedAttempt(
                        attempt.runId(), attempt.attemptNumber(), HeaderMasking.unmasked(responseHeaders)));
            }
        }
        StoredEvent event = snapshot.event();
        return new RevealedEvent(
                event.eventId(), HeaderMasking.unmasked(event.headers()), event.queryString(), List.copyOf(attempts));
    }

    static EventDetail detailOf(EventSnapshot snapshot) {
        return detailOf(snapshot, Set.of());
    }

    static EventDetail detailOf(EventSnapshot snapshot, Set<String> listedHeaders) {
        Map<UUID, List<AttemptDetail>> attemptsByRun = new HashMap<>();
        for (StoredAttempt attempt : snapshot.attempts()) {
            attemptsByRun
                    .computeIfAbsent(attempt.runId(), run -> new ArrayList<>())
                    .add(attemptOf(attempt, listedHeaders));
        }
        List<RunDetail> runs = new ArrayList<>(snapshot.runs().size());
        for (StoredRun run : snapshot.runs()) {
            runs.add(new RunDetail(
                    run.runId(),
                    run.kind(),
                    run.status(),
                    run.cancelReason(),
                    run.attemptCount(),
                    run.nextAttemptAt(),
                    run.createdAt(),
                    run.finishedAt(),
                    List.copyOf(attemptsByRun.getOrDefault(run.runId(), List.of()))));
        }
        StoredEvent event = snapshot.event();
        return new EventDetail(
                event.eventId(),
                event.endpointId(),
                event.endpointName(),
                event.receivedAt(),
                event.correlationId(),
                event.sourceIp(),
                event.contentType(),
                HeaderMasking.mask(event.headers(), listedHeaders),
                QueryStringMasking.mask(event.queryString()),
                EncodedBytes.of(event.body()),
                event.bodySha256(),
                List.copyOf(runs));
    }

    private static AttemptDetail attemptOf(StoredAttempt attempt, Set<String> listedHeaders) {
        List<List<String>> responseHeaders = attempt.responseHeaders();
        return new AttemptDetail(
                attempt.attemptNumber(),
                attempt.startedAt(),
                attempt.finishedAt(),
                attempt.outcome(),
                attempt.statusCode(),
                attempt.durationMillis(),
                attempt.errorDetail(),
                responseHeaders == null ? null : HeaderMasking.mask(responseHeaders, listedHeaders),
                EncodedBytes.ofNullable(attempt.responseExcerpt()));
    }
}
