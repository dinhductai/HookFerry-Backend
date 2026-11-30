package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One event in the list: what arrived, without its headers, query string or body, and its latest run.
 *
 * @param endpointName from Delivery's replica of the endpoint; {@code null} while the replica does not know it
 * @param contentType the stored {@code Content-Type}, or {@code null} if the webhook had none
 * @param bodySize the body's size in bytes
 * @param latestRun the run created last, or {@code null} if the event has none
 */
@Schema(description = "An event without its headers, query string or body, with its latest run")
public record EventSummary(
        UUID eventId,
        UUID endpointId,

        @Schema(description = "From Delivery's replica of the endpoint; null while the replica does not know it")
        @Nullable String endpointName,

        Instant receivedAt,

        @Schema(description = "The stored Content-Type; null if the webhook had none") @Nullable String contentType,

        @Schema(description = "The body's size in bytes") int bodySize,

        @Schema(description = "The run created last; null if the event has none") @Nullable LatestRun latestRun) {}
