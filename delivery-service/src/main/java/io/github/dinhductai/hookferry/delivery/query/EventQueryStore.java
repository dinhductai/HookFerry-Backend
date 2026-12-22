package io.github.dinhductai.hookferry.delivery.query;

import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredAttempt;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredEvent;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredRun;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The query API's read-only transactions. Each returns plain records and ends before anything is masked, encoded or
 * written to the response, so no connection is held for that. Nothing here locks a row or calls another service.
 */
@Service
public class EventQueryStore {

    private final EventQueryRepository events;

    EventQueryStore(EventQueryRepository events) {
        this.events = events;
    }

    /** The newest events, one statement: a plain read-only transaction is consistent enough. */
    @Transactional(readOnly = true)
    public List<EventSummary> latest(int limit) {
        return events.findLatest(limit);
    }

    /** The newest events older than the cursor, one statement too. */
    @Transactional(readOnly = true)
    List<EventSummary> before(EventCursor cursor, int limit) {
        return events.findBefore(cursor, limit);
    }

    /**
     * An event with every run and attempt, in three statements that see one snapshot of the database: PostgreSQL's
     * default, READ COMMITTED, would let a run recorded between two of them show a finished attempt under a run still
     * in progress. One statement when the event is unknown.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<EventSnapshot> snapshot(UUID eventId) {
        return events.findEvent(eventId)
                .map(event -> new EventSnapshot(event, events.findRuns(eventId), events.findAttempts(eventId)));
    }

    /**
     * An event, its runs newest first, and every attempt of those runs, read in one snapshot.
     *
     * @param attempts by run, then by attempt number
     */
    public record EventSnapshot(StoredEvent event, List<StoredRun> runs, List<StoredAttempt> attempts) {}
}
