package io.github.dinhductai.hookferry.delivery.query;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * What the event detail masks, unmasked: the request's header lines and query string, and each attempt's response
 * header lines, all exactly as stored (FR-50). The body and response excerpts are never masked, so they are not here.
 *
 * @param queryString as received; {@code null} when the request had none
 * @param attempts every attempt that received a response, by run, then by number
 */
@Schema(description = "The event's masked values, unmasked: request headers, query string and response headers")
public record RevealedEvent(
        UUID eventId,

        @Schema(description = "Every header line in the order received, unmasked")
        List<HeaderLine> headers,

        @Schema(description = "As received; null when the request had none") @Nullable String queryString,

        @Schema(description = "Each attempt that received a response, with its header lines unmasked")
        List<RevealedAttempt> attempts) {

    /** One attempt's response headers, unmasked. */
    @Schema(description = "An attempt's response header lines, unmasked")
    public record RevealedAttempt(UUID runId, int attemptNumber, List<HeaderLine> responseHeaders) {}
}
