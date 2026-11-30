package io.github.dinhductai.hookferry.delivery.dispatch;

import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.ResponseInfo;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.jspecify.annotations.Nullable;

/**
 * Keeps one response's status, headers and at most the first {@value #EXCERPT_LIMIT} bytes of its body, for one
 * exchange only. It asks for one chunk of the body at a time and cancels the body as soon as the excerpt is full, so
 * memory stays bounded and the rest of a large or endless body is never awaited; the cancelled connection is closed,
 * not reused.
 */
final class ResponseCapture implements BodyHandler<Void> {

    /** The size of {@code delivery_attempt.response_excerpt}. */
    static final int EXCERPT_LIMIT = 16 * 1024;

    private final byte[] excerpt;
    private final CompletableFuture<Void> body = new CompletableFuture<>();

    private volatile @Nullable ResponseInfo response;
    private volatile Flow.@Nullable Subscription subscription;
    private volatile boolean abandoned;

    /** Guarded by {@code this}: chunks arrive on the client's threads, the excerpt is read on the worker's. */
    private int length;

    ResponseCapture() {
        this(EXCERPT_LIMIT);
    }

    ResponseCapture(int limit) {
        this.excerpt = new byte[limit];
    }

    /** Called by the client once the status and headers have arrived. */
    @Override
    public BodySubscriber<Void> apply(ResponseInfo info) {
        response = info;
        return new ExcerptSubscriber();
    }

    /** Whether the status and headers arrived: from then on the status decides the outcome. */
    boolean responded() {
        return response != null;
    }

    /** Stops reading the body: after a timeout, a failure or an interruption. */
    void abandon() {
        abandoned = true;
        Flow.Subscription current = subscription;
        if (current != null) {
            current.cancel();
        }
    }

    /**
     * @param bodyProblem why reading the body stopped early, or {@code null} if the excerpt is complete
     * @throws IllegalStateException if no response arrived
     */
    AttemptResult result(int durationMillis, @Nullable ErrorDetail bodyProblem) {
        ResponseInfo info = response;
        if (info == null) {
            throw new IllegalStateException("No response arrived");
        }
        List<List<String>> headers = new ArrayList<>();
        info.headers().map().forEach((name, values) -> values.forEach(value -> headers.add(List.of(name, value))));
        return AttemptResult.responded(info.statusCode(), durationMillis, List.copyOf(headers), excerpt(), bodyProblem);
    }

    synchronized byte[] excerpt() {
        return Arrays.copyOf(excerpt, length);
    }

    /** Appends what fits; returns whether the excerpt is now full. */
    private synchronized boolean append(List<ByteBuffer> chunks) {
        for (ByteBuffer chunk : chunks) {
            int take = Math.min(chunk.remaining(), excerpt.length - length);
            chunk.get(excerpt, length, take);
            length += take;
        }
        return length == excerpt.length;
    }

    private final class ExcerptSubscriber implements BodySubscriber<Void> {

        @Override
        public void onSubscribe(Flow.Subscription granted) {
            subscription = granted;
            if (abandoned) {
                granted.cancel();
                return;
            }
            granted.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> chunks) {
            if (body.isDone()) {
                return;
            }
            Flow.Subscription current = subscription;
            if (append(chunks)) {
                if (current != null) {
                    current.cancel();
                }
                body.complete(null);
            } else if (current != null && !abandoned) {
                current.request(1);
            }
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            body.complete(null);
        }

        @Override
        public CompletionStage<Void> getBody() {
            return body;
        }
    }
}
