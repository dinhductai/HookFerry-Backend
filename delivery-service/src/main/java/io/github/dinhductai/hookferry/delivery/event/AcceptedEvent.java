package io.github.dinhductai.hookferry.delivery.event;

import java.net.InetAddress;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A webhook as Ingestion accepted it, read from an {@code event.accepted} message and checked.
 *
 * @param sourceAddress the TCP peer address Ingestion saw, or {@code null}
 * @param headers every header line as {@code [name, value]}, in Ingestion's order
 * @param body the exact body bytes
 * @param bodySha256 the 32 bytes of SHA-256 over the body, checked against it
 */
public record AcceptedEvent(
        UUID eventId,
        UUID endpointId,
        Instant receivedAt,
        String correlationId,
        @Nullable InetAddress sourceAddress,
        @Nullable String queryString,
        List<List<String>> headers,
        @Nullable String contentType,
        byte[] body,
        byte[] bodySha256) {

    /** The data an event keeps for ever, the body by its size and hash: two messages for one event must agree on it. */
    public EventIdentity identity() {
        return new EventIdentity(
                endpointId,
                receivedAt,
                correlationId,
                sourceAddress,
                queryString,
                headers,
                contentType,
                body.length,
                HexFormat.of().formatHex(bodySha256));
    }

    /** Names no value: headers, the query string and the body may hold secrets. */
    @Override
    public String toString() {
        return "AcceptedEvent[eventId=" + eventId + ", endpointId=" + endpointId + ", headers=" + headers.size()
                + ", bodyBytes=" + body.length + "]";
    }
}
