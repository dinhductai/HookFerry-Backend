package io.github.dinhductai.hookferry.delivery.dispatch;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * What one attempt produced, as {@code delivery_attempt} stores it.
 *
 * @param statusCode the response status, if one arrived
 * @param durationMillis from the start of the exchange to its end, or {@code null} if nothing was sent
 * @param responseHeaders the response's header lines as {@code [name, value]}, if a response arrived
 * @param responseExcerpt at most the first 16 KiB of the response body, if a response arrived
 * @param errorDetail a fixed reason code, never an exception message; {@code null} for a complete response
 */
record AttemptResult(
        AttemptOutcome outcome,
        @Nullable Integer statusCode,
        @Nullable Integer durationMillis,
        @Nullable List<List<String>> responseHeaders,
        byte @Nullable [] responseExcerpt,
        @Nullable ErrorDetail errorDetail) {

    /** Refused before any network activity. */
    static AttemptResult blocked(ErrorDetail reason) {
        return new AttemptResult(AttemptOutcome.BLOCKED, null, null, null, null, reason);
    }

    /**
     * Building or sending the request failed in a way nothing classifies, such as a bug: the attempt finishes, so the
     * run never loops through lease recovery for it.
     */
    static AttemptResult unexpected() {
        return new AttemptResult(
                AttemptOutcome.CONNECTION_ERROR, null, null, null, null, ErrorDetail.UNEXPECTED_FAILURE);
    }

    /** No response status arrived. */
    static AttemptResult failed(AttemptOutcome outcome, ErrorDetail reason, int durationMillis) {
        return new AttemptResult(outcome, null, durationMillis, null, null, reason);
    }

    /**
     * A response status arrived, so it decides the outcome, even if reading the excerpt failed afterwards.
     *
     * @param bodyProblem why the excerpt may be shorter than the body allowed, or {@code null}
     */
    static AttemptResult responded(
            int statusCode,
            int durationMillis,
            List<List<String>> responseHeaders,
            byte[] excerpt,
            @Nullable ErrorDetail bodyProblem) {
        AttemptOutcome outcome =
                statusCode >= 200 && statusCode < 300 ? AttemptOutcome.SUCCEEDED : AttemptOutcome.HTTP_ERROR;
        return new AttemptResult(outcome, statusCode, durationMillis, responseHeaders, excerpt, bodyProblem);
    }

    /** The run's status once this attempt is recorded. */
    String runStatus() {
        return outcome == AttemptOutcome.SUCCEEDED ? "SUCCEEDED" : "FAILED";
    }

    /** Names no header value and no body byte: either may be sensitive. */
    @Override
    public String toString() {
        return "AttemptResult[outcome=" + outcome + ", statusCode=" + statusCode + ", durationMillis=" + durationMillis
                + ", errorDetail=" + errorDetail + "]";
    }
}
