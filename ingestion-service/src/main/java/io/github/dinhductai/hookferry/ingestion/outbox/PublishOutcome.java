package io.github.dinhductai.hookferry.ingestion.outbox;

import org.jspecify.annotations.Nullable;

/**
 * The outcome of one publish attempt.
 *
 * @param attemptId the attempt's own CorrelationData ID, also sent as Spring's {@code spring_returned_message_correlation}
 *     header; a new one for every attempt, so a late confirm or return can only ever reach its own attempt
 * @param failure why the record must stay PENDING, or {@code null} after a positive confirm for a routed message
 */
record PublishOutcome(String attemptId, @Nullable PublishFailure failure) {

    static PublishOutcome routedAndConfirmed(String attemptId) {
        return new PublishOutcome(attemptId, null);
    }

    static PublishOutcome failed(String attemptId, PublishFailure failure) {
        return new PublishOutcome(attemptId, failure);
    }

    /** Whether the record may be marked DISPATCHED. */
    boolean dispatched() {
        return failure == null;
    }
}
