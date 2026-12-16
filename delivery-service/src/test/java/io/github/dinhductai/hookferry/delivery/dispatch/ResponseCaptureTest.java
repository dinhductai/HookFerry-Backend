package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.apache.hc.core5.http.message.BasicClassicHttpResponse;
import org.junit.jupiter.api.Test;

/** The excerpt's bounds, with bodies the test controls. */
class ResponseCaptureTest {

    @Test
    void stopsReadingOnceTheExcerptIsFullAndNeverAsksForMore() throws IOException {
        ResponseCapture capture = new ResponseCapture(8);
        capture.responded(new BasicClassicHttpResponse(200));
        CountingBody body = new CountingBody(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11});

        boolean ended = capture.read(body);

        assertThat(ended).isFalse();
        assertThat(body.delivered).isEqualTo(8);
        assertThat(capture.excerpt()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }

    @Test
    void keepsAShortBodyWholeAndReportsItsEnd() throws IOException {
        ResponseCapture capture = new ResponseCapture(8);
        capture.responded(new BasicClassicHttpResponse(200));

        boolean ended = capture.read(new ByteArrayInputStream(new byte[] {1, 2}));

        assertThat(ended).isTrue();
        assertThat(capture.result(5, null).responseExcerpt()).containsExactly(1, 2);
    }

    @Test
    void reportsEveryHeaderLineAsAPairWithItsNameInLowerCase() {
        ResponseCapture capture = new ResponseCapture(8);
        BasicClassicHttpResponse response = new BasicClassicHttpResponse(204);
        response.addHeader("Set-Cookie", "a=1");
        response.addHeader("set-cookie", "b=2");
        response.addHeader("X-Test-Only", "Mixed Case Value");

        capture.responded(response);

        AttemptResult result = capture.result(5, null);
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(result.responseHeaders())
                .containsExactly(
                        List.of("set-cookie", "a=1"),
                        List.of("set-cookie", "b=2"),
                        List.of("x-test-only", "Mixed Case Value"));
    }

    @Test
    void hasNoResultBeforeTheResponseArrives() {
        ResponseCapture capture = new ResponseCapture(8);

        assertThat(capture.responded()).isFalse();
        assertThatThrownBy(() -> capture.result(5, null)).isInstanceOf(IllegalStateException.class);
    }

    /** Hands out at most the bytes asked for, and counts them. */
    private static final class CountingBody extends InputStream {

        private final byte[] bytes;
        private int delivered;

        CountingBody(byte[] bytes) {
            this.bytes = bytes;
        }

        @Override
        public int read() {
            return delivered < bytes.length ? bytes[delivered++] : -1;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            if (delivered == bytes.length) {
                return -1;
            }
            int take = Math.min(length, bytes.length - delivered);
            System.arraycopy(bytes, delivered, target, offset, take);
            delivered += take;
            return take;
        }
    }
}
