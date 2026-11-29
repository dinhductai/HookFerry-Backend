package io.github.dinhductai.hookferry.ingestion.intake;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Everything FR-14 stores about one accepted request, read before the transaction starts.
 *
 * @param correlationId the ID that the correlation filter chose for the request
 * @param sourceAddress the TCP peer's address; forwarded-for headers are not trusted
 * @param queryString the raw query string, undecoded, or {@code null} if the URL had none
 * @param headers every header line, duplicates kept, in the order {@link ReceivedHeader} describes
 * @param body the raw bytes, never parsed
 * @param traceparent a valid W3C version 00 trace context, or {@code null}
 */
public record ReceivedWebhook(
        UUID endpointId,
        Instant receivedAt,
        String correlationId,
        @Nullable String sourceAddress,
        @Nullable String queryString,
        List<ReceivedHeader> headers,
        @Nullable String contentType,
        byte[] body,
        @Nullable String traceparent) {

    /** Names no value: headers, the query string and the body may hold secrets. */
    @Override
    public String toString() {
        return "ReceivedWebhook[endpointId=" + endpointId + ", receivedAt=" + receivedAt + ", correlationId="
                + correlationId + ", headers=" + headers.size() + ", bodyBytes=" + body.length + "]";
    }
}
