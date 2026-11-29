package io.github.dinhductai.hookferry.ingestion.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BoundedBodyReaderTest {

    private static final int LIMIT = 1024 * 1024;

    @Test
    void returnsEveryByteOfABodyExactlyAtTheLimit() throws IOException {
        byte[] body = randomBytes(LIMIT);

        byte[] read = BoundedBodyReader.read(new ByteArrayInputStream(body), LIMIT, LIMIT);

        assertThat(read).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void readsAnEmptyBodyWithOrWithoutContentLength(long declaredLength) throws IOException {
        assertThat(BoundedBodyReader.read(InputStream.nullInputStream(), declaredLength, LIMIT))
                .isEmpty();
    }

    @Test
    void refusesADeclaredLengthOverTheLimitBeforeReadingAnything() {
        CountingStream body = new CountingStream(randomBytes(16));

        assertThatThrownBy(() -> BoundedBodyReader.read(body, LIMIT + 1L, LIMIT))
                .isInstanceOfSatisfying(PayloadTooLargeException.class, tooLarge -> {
                    assertThat(tooLarge.isDeclared()).isTrue();
                    assertThat(tooLarge.limitBytes()).isEqualTo(LIMIT);
                });
        assertThat(body.bytesRead).isZero();
    }

    @Test
    void refusesAnUndeclaredBodyOneByteOverTheLimitAfterReadingOnlyThatByte() {
        CountingStream body = new CountingStream(randomBytes(LIMIT * 3));

        assertThatThrownBy(() -> BoundedBodyReader.read(body, -1, LIMIT))
                .isInstanceOfSatisfying(
                        PayloadTooLargeException.class,
                        tooLarge -> assertThat(tooLarge.isDeclared()).isFalse());
        assertThat(body.bytesRead).isEqualTo(LIMIT + 1L);
    }

    @Test
    void neverQuotesTheBodyInTheException() {
        byte[] body = "test-only-secret-body".repeat(10).getBytes();

        assertThatThrownBy(() -> BoundedBodyReader.read(new ByteArrayInputStream(body), -1, 16))
                .hasMessage("The body is larger than the limit of 16 bytes");
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    /** Counts what the reader takes from the stream. */
    private static final class CountingStream extends ByteArrayInputStream {

        private long bytesRead;

        CountingStream(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                bytesRead += read;
            }
            return read;
        }
    }
}
