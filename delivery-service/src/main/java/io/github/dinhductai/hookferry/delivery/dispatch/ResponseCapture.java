package io.github.dinhductai.hookferry.delivery.dispatch;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one response's status, headers and at most the first {@value #EXCERPT_LIMIT} bytes of its body, for one
 * exchange only. The exchange's thread fills it; the worker reads it, also after it stopped waiting for the exchange,
 * so every field is safe to read from another thread.
 */
final class ResponseCapture {

    /** The size of {@code delivery_attempt.response_excerpt}. */
    static final int EXCERPT_LIMIT = 16 * 1024;

    private static final int CHUNK = 4096;

    private final byte[] excerpt;

    private volatile @Nullable Integer statusCode;
    private volatile List<List<String>> headers = List.of();

    /** Guarded by {@code this}: bytes arrive on the exchange's thread, the excerpt is read on the worker's. */
    private int length;

    ResponseCapture() {
        this(EXCERPT_LIMIT);
    }

    ResponseCapture(int limit) {
        this.excerpt = new byte[limit];
    }

    /**
     * Records the status and header lines once they have arrived. Header names are kept in lower case, as stored
     * since S8; the values and the order of the lines are kept as received.
     */
    void responded(ClassicHttpResponse response) {
        List<List<String>> lines = new ArrayList<>();
        for (Header header : response.getHeaders()) {
            lines.add(List.of(header.getName().toLowerCase(Locale.ROOT), header.getValue()));
        }
        headers = List.copyOf(lines);
        statusCode = response.getCode();
    }

    /** Whether the status and headers arrived: from then on the status decides the outcome. */
    boolean responded() {
        return statusCode != null;
    }

    /**
     * Reads the body until the excerpt is full or the body ends, and never further, so a large or endless body is
     * never awaited.
     *
     * @return whether the body ended within the excerpt; if not, the caller discards the connection
     */
    boolean read(InputStream body) throws IOException {
        byte[] chunk = new byte[CHUNK];
        while (true) {
            int room = room();
            if (room == 0) {
                return false;
            }
            int read = body.read(chunk, 0, Math.min(room, chunk.length));
            if (read < 0) {
                return true;
            }
            append(chunk, read);
        }
    }

    /**
     * @param bodyProblem why reading the body stopped early, or {@code null} if the excerpt is complete
     * @throws IllegalStateException if no response arrived
     */
    AttemptResult result(int durationMillis, @Nullable ErrorDetail bodyProblem) {
        Integer status = statusCode;
        if (status == null) {
            throw new IllegalStateException("No response arrived");
        }
        return AttemptResult.responded(status, durationMillis, headers, excerpt(), bodyProblem);
    }

    synchronized byte[] excerpt() {
        return Arrays.copyOf(excerpt, length);
    }

    private synchronized int room() {
        return excerpt.length - length;
    }

    private synchronized void append(byte[] chunk, int count) {
        int take = Math.min(count, excerpt.length - length);
        System.arraycopy(chunk, 0, excerpt, length, take);
        length += take;
    }
}
