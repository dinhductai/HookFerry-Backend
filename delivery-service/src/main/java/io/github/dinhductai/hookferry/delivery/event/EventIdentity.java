package io.github.dinhductai.hookferry.delivery.event;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * An event's immutable data, comparable with {@code equals}: the body by its size and its SHA-256 in hex, the source
 * address as an {@link InetAddress}, so that two spellings of one IPv6 address are equal.
 */
public record EventIdentity(
        UUID endpointId,
        Instant receivedAt,
        String correlationId,
        @Nullable InetAddress sourceAddress,
        @Nullable String queryString,
        List<List<String>> headers,
        @Nullable String contentType,
        int bodySize,
        String bodySha256) {

    /** Names no value: headers and the query string may hold secrets. */
    @Override
    public String toString() {
        return "EventIdentity[endpointId=" + endpointId + ", headers=" + headers.size() + ", bodySize=" + bodySize
                + "]";
    }
}
