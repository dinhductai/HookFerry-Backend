package io.github.dinhductai.hookferry.delivery.dispatch;

import java.util.List;
import java.util.UUID;

/**
 * An attempt that was started and committed: everything its worker needs to send it, held by that worker only.
 *
 * @param attemptNumber the run's attempt count after the claim, which also fences the result
 * @param destinationUrl the run's destination snapshot; never logged, it may hold credentials
 * @param headers the event's stored header lines as {@code [name, value]}
 * @param body the event's exact body bytes
 */
public record ClaimedAttempt(
        UUID runId,
        UUID eventId,
        String runKind,
        int attemptNumber,
        String destinationUrl,
        String correlationId,
        List<List<String>> headers,
        byte[] body) {

    /** Names no destination, header or body byte. */
    @Override
    public String toString() {
        return "ClaimedAttempt[runId=" + runId + ", eventId=" + eventId + ", attemptNumber=" + attemptNumber + "]";
    }
}
