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
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The query API's answers. The store's transaction has ended before anything here runs: masking the headers and the
 * query string and encoding the bytes use detached records, with no connection held.
 */
@Service
public class EventQueries {

    private final EventQueryStore store;

    EventQueries(EventQueryStore store) {
        this.store = store;
    }

    public EventList latest(int limit) {
        return new EventList(store.latest(limit));
    }

    public Optional<EventDetail> detail(UUID eventId) {
        return store.snapshot(eventId).map(EventQueries::detailOf);
    }

    static EventDetail detailOf(EventSnapshot snapshot) {
        Map<UUID, List<AttemptDetail>> attemptsByRun = new HashMap<>();
        for (StoredAttempt attempt : snapshot.attempts()) {
            attemptsByRun
                    .computeIfAbsent(attempt.runId(), run -> new ArrayList<>())
                    .add(attemptOf(attempt));
        }
        List<RunDetail> runs = new ArrayList<>(snapshot.runs().size());
        for (StoredRun run : snapshot.runs()) {
            runs.add(new RunDetail(
                    run.runId(),
                    run.kind(),
                    run.status(),
                    run.cancelReason(),
                    run.attemptCount(),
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
                HeaderMasking.mask(event.headers()),
                QueryStringMasking.mask(event.queryString()),
                EncodedBytes.of(event.body()),
                event.bodySha256(),
                List.copyOf(runs));
    }

    private static AttemptDetail attemptOf(StoredAttempt attempt) {
        List<List<String>> responseHeaders = attempt.responseHeaders();
        return new AttemptDetail(
                attempt.attemptNumber(),
                attempt.startedAt(),
                attempt.finishedAt(),
                attempt.outcome(),
                attempt.statusCode(),
                attempt.durationMillis(),
                attempt.errorDetail(),
                responseHeaders == null ? null : HeaderMasking.mask(responseHeaders),
                EncodedBytes.ofNullable(attempt.responseExcerpt()));
    }
}
