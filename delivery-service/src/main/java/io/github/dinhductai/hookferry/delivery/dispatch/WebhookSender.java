package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.config.DeliverySettings;
import io.github.dinhductai.hookferry.delivery.dispatch.DestinationGuard.DestinationBlockedException;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.ManagedHttpClientConnectionFactory;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.config.Http1Config;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.MDC;

/**
 * Sends one attempt's request with Apache HttpClient 5 (M1-6, K3), one client for the service: HTTP/1.1, no proxy,
 * redirects never followed, no automatic retry, no cookies, no authentication, no content decompression, and the
 * JVM's TLS certificate and host name verification. Every connection goes to an address the given {@link DnsResolver}
 * returned, so the address that resolver checked is the address the request reaches.
 *
 * <p>One deadline covers the whole exchange, from resolving the host to the end of the response excerpt. The exchange
 * runs on its own virtual thread; the worker waits for it at most until the deadline and then cancels it, which closes
 * its connection. A slow DNS lookup therefore never holds the worker past the deadline, though the lookup itself goes
 * on in the background until the system resolver gives up. Cancelling cannot undo what the destination already
 * received: it may have processed a request whose attempt ends as a timeout or is interrupted.
 *
 * <p>The client makes no request the attempt does not record. After a failed connect or TLS handshake it tries the
 * resolver's next address, when no request was sent yet, and then reports the last address's failure. It never repeats
 * a request, follows a redirect or answers an authentication challenge. Besides the given headers it writes only
 * {@code Host}, {@code Content-Length}, {@code Connection: keep-alive} and {@code User-Agent}.
 */
final class WebhookSender implements AutoCloseable {

    /**
     * Header names the request itself owns; a caller that sets one gets {@link ErrorDetail#UNSENDABLE_REQUEST}, as the
     * JDK client refused them before M1-6. {@link OutgoingHeaders} never forwards them.
     */
    private static final Set<String> CLIENT_OWNED =
            Set.of("connection", "content-length", "expect", "host", "upgrade", "transfer-encoding");

    /** Bounds what one response's header block may hold in memory: at most 64 lines of at most 8 KiB. */
    private static final Http1Config HEADER_LIMITS = Http1Config.custom()
            .setMaxLineLength(8 * 1024)
            .setMaxHeaderCount(64)
            .build();

    /** A pooled connection is never reused after this long, so it never outlives its address check by much. */
    private static final TimeValue CONNECTION_TIME_TO_LIVE = TimeValue.ofSeconds(60);

    private static final int MAX_CONNECTIONS = 2 * DispatcherProperties.MAX_WORKERS;

    private final CloseableHttpClient client;
    private final RequestConfig requestDefaults;
    private final ExecutorService exchanges = Executors.newVirtualThreadPerTaskExecutor();
    /**
     * @param connectTimeout the longest wait for a connection
     * @param resolver the only source of the addresses connections go to
     */
    WebhookSender(Duration connectTimeout, DnsResolver resolver) {
        PoolingHttpClientConnectionManager connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setConnectionFactory(ManagedHttpClientConnectionFactory.builder()
                        .http1Config(HEADER_LIMITS)
                        .build())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(connectTimeout))
                        // For the TLS handshake; the exchange's own deadline is never longer.
                        .setSocketTimeout(Timeout.ofSeconds(DeliverySettings.LONGEST_TIMEOUT_SECONDS))
                        .setTimeToLive(CONNECTION_TIME_TO_LIVE)
                        .build())
                .setMaxConnTotal(MAX_CONNECTIONS)
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .build();
        this.requestDefaults = RequestConfig.custom()
                .setExpectContinueEnabled(false)
                .setRedirectsEnabled(false)
                .build();
        this.client = HttpClients.custom()
                .setConnectionManager(connections)
                .setDefaultRequestConfig(requestDefaults)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableAuthCaching()
                .disableContentCompression()
                .build();
    }

    /**
     * Posts the body to the destination with exactly these headers.
     *
     * @param timeout the deadline of the whole exchange, resolving and connecting included: the endpoint's setting
     * @throws InterruptedException if the worker is interrupted, such as at shutdown: the exchange is cancelled, and
     *     the attempt stays unrecorded, for lease recovery
     */
    AttemptResult send(URI destination, List<Header> headers, byte[] body, Duration timeout)
            throws InterruptedException {
        HttpPost request;
        try {
            request = new HttpPost(destination);
            for (Header header : headers) {
                if (CLIENT_OWNED.contains(header.name().toLowerCase(Locale.ROOT))) {
                    return AttemptResult.blocked(ErrorDetail.UNSENDABLE_REQUEST);
                }
                request.addHeader(header.name(), header.value());
            }
            request.setConfig(RequestConfig.copy(requestDefaults)
                    .setResponseTimeout(Timeout.of(timeout))
                    .build());
            request.setEntity(new ByteArrayEntity(body, null));
        } catch (IllegalArgumentException e) {
            return AttemptResult.blocked(ErrorDetail.UNSENDABLE_REQUEST);
        }
        ResponseCapture capture = new ResponseCapture();
        long started = System.nanoTime();
        Map<String, String> logContext = MDC.getCopyOfContextMap();
        Future<?> exchange = exchanges.submit(() -> {
            // The guard logs a refusal on this thread: it carries the worker's correlation ID.
            if (logContext != null) {
                MDC.setContextMap(logContext);
            }
            exchange(request, capture);
            return null;
        });
        try {
            exchange.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            return capture.result(millisSince(started), null);
        } catch (TimeoutException e) {
            cancel(request, exchange);
            return capture.responded()
                    ? capture.result(millisSince(started), ErrorDetail.RESPONSE_BODY_TIMEOUT)
                    : AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.RESPONSE_TIMEOUT, millisSince(started));
        } catch (ExecutionException e) {
            cancel(request, exchange);
            Throwable failure = e.getCause() == null ? e : e.getCause();
            if (capture.responded()) {
                ErrorDetail bodyProblem = failure instanceof SocketTimeoutException
                        ? ErrorDetail.RESPONSE_BODY_TIMEOUT
                        : ErrorDetail.RESPONSE_BODY_FAILED;
                return capture.result(millisSince(started), bodyProblem);
            }
            return classify(failure, millisSince(started));
        } catch (InterruptedException e) {
            cancel(request, exchange);
            throw e;
        }
    }

    /** Stops the client and closes its connections; requests still in flight are cancelled. */
    @Override
    public void close() {
        client.close(CloseMode.IMMEDIATE);
        exchanges.shutdownNow();
    }

    /**
     * Runs on the exchange's own thread. A body that ends within the excerpt leaves its connection to the pool; one
     * that does not is cut off: closing the response without reading the rest discards the connection.
     */
    private void exchange(HttpPost request, ResponseCapture capture) throws IOException {
        ClassicHttpResponse response = client.executeOpen(null, request, null);
        capture.responded(response);
        HttpEntity entity = response.getEntity();
        boolean ended = false;
        try {
            if (entity == null) {
                ended = true;
            } else {
                InputStream body = entity.getContent();
                ended = capture.read(body);
            }
        } finally {
            if (ended) {
                response.close();
            } else {
                request.cancel();
            }
        }
    }

    private static void cancel(HttpPost request, Future<?> exchange) {
        request.cancel();
        exchange.cancel(true);
    }

    private static AttemptResult classify(Throwable failure, int durationMillis) {
        boolean tls = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof SSLPeerUnverifiedException) {
                return AttemptResult.failed(
                        AttemptOutcome.CONNECTION_ERROR, ErrorDetail.TLS_CERTIFICATE_INVALID, durationMillis);
            }
            tls |= cause instanceof SSLException;
        }
        if (tls) {
            return AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.TLS_FAILED, durationMillis);
        }
        return switch (failure) {
            case ConnectTimeoutException timeout ->
                AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.CONNECT_TIMEOUT, durationMillis);
            case SocketTimeoutException timeout ->
                AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.RESPONSE_TIMEOUT, durationMillis);
            case DestinationBlockedException blocked -> AttemptResult.blocked(ErrorDetail.DESTINATION_BLOCKED);
            case UnknownHostException unresolved ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.DNS_FAILED, durationMillis);
            case ConnectException refused ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.CONNECT_FAILED, durationMillis);
            case IOException lost ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.CONNECTION_LOST, durationMillis);
            default ->
                AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.UNEXPECTED_FAILURE, durationMillis);
        };
    }

    private static int millisSince(long startedNanos) {
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        return (int) Math.min(Integer.MAX_VALUE, millis);
    }
}
