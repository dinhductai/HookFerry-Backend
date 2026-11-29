package io.github.dinhductai.hookferry.ingestion.intake;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads a request body into memory, never more than one byte past the limit. A Content-Length over the limit is
 * refused before anything is read; a body without one (chunked) is refused as soon as it passes the limit. Call it
 * outside any transaction: it waits on the network.
 */
final class BoundedBodyReader {

    private static final int BUFFER_BYTES = 8192;

    private BoundedBodyReader() {}

    /**
     * @param declaredLength the request's Content-Length, or -1 if it has none
     * @return every byte of the body, exactly as sent
     * @throws PayloadTooLargeException if the body is longer than {@code limitBytes}
     * @throws IOException if the client stops sending or the connection fails
     */
    static byte[] read(InputStream body, long declaredLength, long limitBytes) throws IOException {
        if (declaredLength > limitBytes) {
            throw new PayloadTooLargeException(limitBytes, true);
        }
        int expected = (int) Math.min(declaredLength >= 0 ? declaredLength : BUFFER_BYTES, limitBytes);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(expected);
        byte[] buffer = new byte[BUFFER_BYTES];
        long total = 0;
        while (true) {
            // Never ask for more than one byte past the limit: that byte alone proves the body is too large.
            int wanted = (int) Math.min(buffer.length, limitBytes + 1 - total);
            int read = body.read(buffer, 0, wanted);
            if (read == -1) {
                return bytes.toByteArray();
            }
            total += read;
            if (total > limitBytes) {
                throw new PayloadTooLargeException(limitBytes, false);
            }
            bytes.write(buffer, 0, read);
        }
    }
}
