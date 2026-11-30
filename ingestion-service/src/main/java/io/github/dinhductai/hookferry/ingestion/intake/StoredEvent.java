package io.github.dinhductai.hookferry.ingestion.intake;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An accepted event as stored, read back for publishing.
 *
 * @param sourceAddress the TCP peer address, or {@code null}
 * @param headers every header line as {@code [name, value]}, in the stored order
 * @param body the exact bytes received
 * @param bodySha256 the 32 bytes of SHA-256 over the body, as stored at acceptance
 */
public record StoredEvent(
        UUID eventId,
        UUID endpointId,
        Instant receivedAt,
        @Nullable String sourceAddress,
        @Nullable String queryString,
        List<List<String>> headers,
        @Nullable String contentType,
        byte[] body,
        byte[] bodySha256) {

    /** Names no value: headers, the query string and the body may hold secrets. */
    @Override
    public String toString() {
        return "StoredEvent[eventId=" + eventId + ", endpointId=" + endpointId + ", headers=" + headers.size()
                + ", bodyBytes=" + body.length + "]";
    }
}
