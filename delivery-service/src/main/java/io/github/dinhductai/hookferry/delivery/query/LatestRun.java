package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An event's latest run in the list: the run created last, the run ID breaking a tie.
 *
 * @param kind {@code INITIAL}; M2 adds other kinds
 * @param status {@code QUEUED}, {@code IN_PROGRESS}, {@code SUCCEEDED}, {@code FAILED}, {@code EXHAUSTED} or
 *     {@code CANCELLED}
 * @param attemptCount the attempts started so far, interrupted ones included
 * @param nextAttemptAt when a QUEUED run is due, whether for its first attempt or a retry
 * @param lastAttempt the attempt with the highest number, finished or not; {@code null} before the first attempt
 */
@Schema(description = "The run created last, the run ID breaking a tie")
public record LatestRun(
        UUID runId,

        @Schema(description = "INITIAL; later milestones add other kinds")
        String kind,

        @Schema(allowableValues = {"QUEUED", "IN_PROGRESS", "SUCCEEDED", "FAILED", "EXHAUSTED", "CANCELLED"})
        String status,

        @Schema(
                description = "Why the run was cancelled (M1-5); null unless CANCELLED",
                allowableValues = {"ENDPOINT_DISABLED", "ENDPOINT_DELETED", "DESTINATION_CHANGED", "ENDPOINT_UNKNOWN"})
        @Nullable String cancelReason,

        @Schema(description = "Attempts started so far, interrupted ones included")
        int attemptCount,

        @Schema(description = "When a QUEUED run is due for its next attempt (M2-1); null for any other status")
        @Nullable Instant nextAttemptAt,

        @Schema(description = "The attempt with the highest number, finished or not; null before the first attempt")
        @Nullable LastAttempt lastAttempt) {}
