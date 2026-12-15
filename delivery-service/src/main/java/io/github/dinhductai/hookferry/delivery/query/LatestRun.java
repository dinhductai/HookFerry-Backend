package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An event's latest run in the list: the run created last, the run ID breaking a tie.
 *
 * @param kind {@code INITIAL}; M2 adds other kinds
 * @param status {@code QUEUED}, {@code IN_PROGRESS}, {@code SUCCEEDED} or {@code FAILED}
 * @param attemptCount the attempts started so far, interrupted ones included
 * @param lastAttempt the attempt with the highest number, finished or not; {@code null} before the first attempt
 */
@Schema(description = "The run created last, the run ID breaking a tie")
public record LatestRun(
        UUID runId,

        @Schema(description = "INITIAL; later milestones add other kinds")
        String kind,

        @Schema(allowableValues = {"QUEUED", "IN_PROGRESS", "SUCCEEDED", "FAILED", "CANCELLED"})
        String status,

        @Schema(
                description = "Why the run was cancelled before it was sent (M1-5); null unless CANCELLED",
                allowableValues = {"ENDPOINT_DISABLED", "ENDPOINT_DELETED", "DESTINATION_CHANGED"})
        @Nullable String cancelReason,

        @Schema(description = "Attempts started so far, interrupted ones included")
        int attemptCount,

        @Schema(description = "The attempt with the highest number, finished or not; null before the first attempt")
        @Nullable LastAttempt lastAttempt) {}
