package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * A run's attempt with the highest number, as stored. An attempt still in flight has no finish time, outcome or
 * status code: nothing is filled in for it.
 *
 * @param finishedAt {@code null} while the attempt is in flight
 * @param outcome {@code null} while the attempt is in flight
 * @param statusCode the destination's status, or {@code null} if none arrived or the attempt is in flight
 * @param durationMillis {@code null} while the attempt is in flight, or if it was interrupted
 */
@Schema(description = "The attempt with the highest number. One in flight has no finish time, outcome or status code.")
public record LastAttempt(
        int attemptNumber,
        Instant startedAt,

        @Schema(description = "null while the attempt is in flight") @Nullable Instant finishedAt,

        @Schema(
                description = "null while the attempt is in flight",
                allowableValues = {"SUCCEEDED", "HTTP_ERROR", "TIMEOUT", "CONNECTION_ERROR", "BLOCKED", "INTERRUPTED"})
        @Nullable String outcome,

        @Schema(description = "The destination's status; null if none arrived or the attempt is in flight") @Nullable Integer statusCode,

        @Schema(description = "null while the attempt is in flight, or if it was interrupted") @Nullable Integer durationMillis) {}
