package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One run of an event, with its attempts by number. Its destination is never shown: it may hold credentials.
 *
 * @param finishedAt when the run ended; {@code null} while it is queued or in progress
 */
@Schema(description = "A run with its attempts; its destination is never shown")
public record RunDetail(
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

        Instant createdAt,

        @Schema(description = "null while the run is queued or in progress") @Nullable Instant finishedAt,

        @Schema(description = "By attempt number") List<AttemptDetail> attempts) {}
