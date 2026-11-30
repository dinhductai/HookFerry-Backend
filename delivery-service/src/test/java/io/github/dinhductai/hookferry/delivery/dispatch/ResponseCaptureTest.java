package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

/** The excerpt's flow control, with a subscription the test counts. */
class ResponseCaptureTest {

    private final CountingSubscription subscription = new CountingSubscription();

    @Test
    void asksForOneChunkAtATimeAndCancelsOnceTheExcerptIsFull() {
        ResponseCapture capture = new ResponseCapture(8);
        BodySubscriber<Void> body = capture.apply(response());

        body.onSubscribe(subscription);
        body.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2, 3})));
        body.onNext(List.of(ByteBuffer.wrap(new byte[] {4, 5}), ByteBuffer.wrap(new byte[] {6, 7, 8, 9, 10})));
        body.onNext(List.of(ByteBuffer.wrap(new byte[] {11})));

        assertThat(subscription.requested).isEqualTo(2);
        assertThat(subscription.cancelled).isTrue();
        assertThat(body.getBody().toCompletableFuture()).isCompleted();
        assertThat(capture.excerpt()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }

    @Test
    void keepsAShortBodyWhole() {
        ResponseCapture capture = new ResponseCapture(8);
        BodySubscriber<Void> body = capture.apply(response());

        body.onSubscribe(subscription);
        body.onNext(List.of(ByteBuffer.wrap(new byte[] {1, 2})));
        body.onComplete();

        assertThat(subscription.cancelled).isFalse();
        assertThat(capture.result(5, null).responseExcerpt()).containsExactly(1, 2);
    }

    @Test
    void cancelsTheBodyWhenAbandonedEvenBeforeItsSubscription() {
        ResponseCapture capture = new ResponseCapture(8);
        BodySubscriber<Void> body = capture.apply(response());

        capture.abandon();
        body.onSubscribe(subscription);

        assertThat(subscription.cancelled).isTrue();
        assertThat(subscription.requested).isZero();
    }

    @Test
    void reportsEveryHeaderValueAsAPair() {
        ResponseCapture capture = new ResponseCapture(8);
        capture.apply(response());

        assertThat(capture.result(5, null).responseHeaders())
                .containsExactly(List.of("set-cookie", "a=1"), List.of("set-cookie", "b=2"));
    }

    private static ResponseInfo response() {
        HttpHeaders headers = HttpHeaders.of(Map.of("set-cookie", List.of("a=1", "b=2")), (name, value) -> true);
        return new ResponseInfo() {
            @Override
            public int statusCode() {
                return 200;
            }

            @Override
            public HttpHeaders headers() {
                return headers;
            }

            @Override
            public HttpClient.Version version() {
                return HttpClient.Version.HTTP_1_1;
            }
        };
    }

    private static final class CountingSubscription implements Flow.Subscription {

        long requested;
        boolean cancelled;

        @Override
        public void request(long n) {
            requested += n;
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}
