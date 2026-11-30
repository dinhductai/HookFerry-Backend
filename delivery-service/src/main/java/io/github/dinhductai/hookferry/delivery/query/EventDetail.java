package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * One stored event with every run and attempt. Header values and the query string are masked where they may hold a
 * secret; the body is not, and may.
 *
 * @param endpointName from Delivery's replica of the endpoint; {@code null} while the replica does not know it
 * @param sourceIp the address Ingestion saw the webhook come from, or {@code null}
 * @param queryString masked; {@code null} when the request had none, empty when it had an empty one, {@code ***} when
 *     it could not be classified
 * @param runs newest first, the run ID breaking a tie
 */
@Schema(description = "An event with every run and attempt; sensitive header and query values masked, the body not")
public record EventDetail(
        UUID eventId,
        UUID endpointId,

        @Schema(description = "From Delivery's replica of the endpoint; null while the replica does not know it")
        @Nullable String endpointName,

        Instant receivedAt,

        @Schema(description = "The correlation ID Ingestion gave the webhook")
        String correlationId,

        @Schema(description = "The address Ingestion saw the webhook come from; null if unknown") @Nullable String sourceIp,

        @Schema(description = "The stored Content-Type; null if the webhook had none") @Nullable String contentType,

        @Schema(description = "Every header line in the order received, sensitive values masked")
        List<HeaderLine> headers,

        @Schema(
                description = "Sensitive parameter values masked; null when the request had none, empty when it"
                        + " was empty, *** when it could not be classified")
        @Nullable String queryString,

        EncodedBytes body,

        @Schema(description = "SHA-256 of the body, as lower-case hexadecimal")
        String bodySha256,

        @Schema(description = "Newest first, the run ID breaking a tie")
        List<RunDetail> runs) {}
