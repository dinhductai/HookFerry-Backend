package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One attempt as stored. An attempt in flight has no finish time, outcome, status, duration or response: nothing is
 * filled in for it.
 *
 * @param errorDetail a fixed code such as {@code RESPONSE_TIMEOUT} or {@code LEASE_EXPIRED}, or {@code null}
 * @param responseHeaders sensitive values masked; {@code null} when no response arrived
 * @param responseExcerpt the first 16 KiB of the response body, not masked; {@code null} when no response arrived,
 *     empty for an empty body
 */
@Schema(description = "An attempt as stored; one in flight has no finish time, outcome, status, duration or response")
public record AttemptDetail(
        int attemptNumber,
        Instant startedAt,

        @Schema(description = "null while the attempt is in flight") @Nullable Instant finishedAt,

        @Schema(
                description = "null while the attempt is in flight",
                allowableValues = {"SUCCEEDED", "HTTP_ERROR", "TIMEOUT", "CONNECTION_ERROR", "BLOCKED", "INTERRUPTED"})
        @Nullable String outcome,

        @Schema(description = "The destination's status; null if none arrived") @Nullable Integer statusCode,

        @Schema(description = "Milliseconds the attempt took; null while in flight or when interrupted") @Nullable Integer durationMillis,

        @Schema(description = "A fixed code such as RESPONSE_TIMEOUT or LEASE_EXPIRED; null if none") @Nullable String errorDetail,

        @Schema(description = "Sensitive values masked; null when no response arrived") @Nullable List<HeaderLine> responseHeaders,

        @Schema(
                description = "The first 16 KiB of the response body, not masked; null when no response arrived,"
                        + " empty for an empty body")
        @Nullable EncodedBytes responseExcerpt) {}
