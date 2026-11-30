package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

/**
 * Sends one attempt's request with Java's built-in {@link HttpClient}, one client for the service: HTTP/1.1 only, no
 * proxy, redirects never followed, no cookie handler and no authenticator, and the JVM's TLS certificate and host
 * name verification.
 *
 * <p>One deadline covers the whole exchange, from connecting to the end of the response excerpt; the client's own
 * request timeout only covers the response headers. When the deadline passes or the worker is interrupted, the
 * exchange is cancelled and its connection closed. Cancelling cannot undo what the destination already received: it
 * may have processed a request whose attempt ends as a timeout or is interrupted.
 *
 * <p>The client makes no request the attempt does not record. It repeats a POST only after a failed connect, when
 * nothing was sent, and never follows a redirect or answers an authentication challenge. The JVM switch that would
 * let it repeat a POST on a lost connection, {@code jdk.httpclient.enableAllMethodRetry}, and the one that turns off
 * host name verification, {@code jdk.internal.httpclient.disableHostnameVerification}, stop the service from
 * starting.
 *
 * <p>HTTP/1.1 is forced because for {@code http://} the client's HTTP/2 default first asks to upgrade, adding the
 * hop-by-hop headers {@code Connection}, {@code Upgrade} and {@code HTTP2-Settings}.
 */
final class WebhookSender implements AutoCloseable {

    static final String ALL_METHOD_RETRY = "jdk.httpclient.enableAllMethodRetry";
    static final String NO_HOSTNAME_VERIFICATION = "jdk.internal.httpclient.disableHostnameVerification";

    private final HttpClient client;
    private final Duration requestTimeout;

    /**
     * @param connectTimeout the longest wait for a connection
     * @param requestTimeout the deadline of the whole exchange, connecting included
     */
    WebhookSender(Duration connectTimeout, Duration requestTimeout) {
        requireSafeClientSettings(System.getProperties());
        this.requestTimeout = requestTimeout;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(connectTimeout)
                .build();
    }

    /**
     * Refuses JVM settings that would let the client send requests no attempt records, or skip host name checks. As
     * the JDK reads them, a switch set to an empty value is on.
     */
    static void requireSafeClientSettings(Properties system) {
        for (String unsafe : List.of(ALL_METHOD_RETRY, NO_HOSTNAME_VERIFICATION)) {
            String value = system.getProperty(unsafe);
            if (value != null && (value.isEmpty() || Boolean.parseBoolean(value))) {
                throw new IllegalStateException("The JVM setting " + unsafe + " is not allowed for Delivery");
            }
        }
    }

    /**
     * Posts the body to the destination with exactly these headers, waiting at most the request deadline.
     *
     * @throws InterruptedException if the worker is interrupted, such as at shutdown: the exchange is cancelled, and
     *     the attempt stays unrecorded, for lease recovery
     */
    AttemptResult send(URI destination, List<Header> headers, byte[] body) throws InterruptedException {
        HttpRequest request;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(destination)
                    .timeout(requestTimeout)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            headers.forEach(header -> builder.header(header.name(), header.value()));
            request = builder.build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return AttemptResult.blocked(ErrorDetail.UNSENDABLE_REQUEST);
        }
        ResponseCapture capture = new ResponseCapture();
        long started = System.nanoTime();
        CompletableFuture<HttpResponse<Void>> exchange;
        try {
            exchange = client.sendAsync(request, capture);
        } catch (IllegalArgumentException e) {
            return AttemptResult.blocked(ErrorDetail.UNSENDABLE_REQUEST);
        }
        try {
            exchange.get(requestTimeout.toNanos(), TimeUnit.NANOSECONDS);
            return capture.result(millisSince(started), null);
        } catch (TimeoutException e) {
            cancel(exchange, capture);
            return capture.responded()
                    ? capture.result(millisSince(started), ErrorDetail.RESPONSE_BODY_TIMEOUT)
                    : AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.RESPONSE_TIMEOUT, millisSince(started));
        } catch (ExecutionException e) {
            cancel(exchange, capture);
            Throwable failure = e.getCause() == null ? e : unwrap(e.getCause());
            if (capture.responded()) {
                ErrorDetail bodyProblem = failure instanceof HttpTimeoutException
                        ? ErrorDetail.RESPONSE_BODY_TIMEOUT
                        : ErrorDetail.RESPONSE_BODY_FAILED;
                return capture.result(millisSince(started), bodyProblem);
            }
            return classify(failure, millisSince(started));
        } catch (InterruptedException e) {
            cancel(exchange, capture);
            throw e;
        }
    }

    /** Stops the client and closes its connections; requests still in flight are cancelled. */
    @Override
    public void close() {
        client.shutdownNow();
    }

    private static void cancel(CompletableFuture<?> exchange, ResponseCapture capture) {
        capture.abandon();
        exchange.cancel(true);
    }

    private static AttemptResult classify(Throwable failure, int durationMillis) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.TLS_FAILED, durationMillis);
            }
        }
        return switch (failure) {
            case HttpConnectTimeoutException timeout ->
                AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.CONNECT_TIMEOUT, durationMillis);
            case HttpTimeoutException timeout ->
                AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.RESPONSE_TIMEOUT, durationMillis);
            case ConnectException refused ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.CONNECT_FAILED, durationMillis);
            case IOException lost ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.CONNECTION_LOST, durationMillis);
            default ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.UNEXPECTED_FAILURE, durationMillis);
        };
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private static int millisSince(long startedNanos) {
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        return (int) Math.min(Integer.MAX_VALUE, millis);
    }
}
