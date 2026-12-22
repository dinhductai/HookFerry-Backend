package io.github.dinhductai.hookferry.bff.relay;

import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.bff.discovery.DiscoveryRouting;
import io.github.dinhductai.hookferry.bff.relay.UpstreamFailedException.Failure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * Relays a request on one of the BFF's routes to a service's API, Delivery's query API or, since M1-5, Management's
 * admin API, and streams the answer back. One instance per service.
 *
 * <p>The service gets a new request, never a copy of the client's: the same method; the URL the controller built from
 * the route; the client's {@code Accept}; for a change, the body the controller read, its {@code Content-Type} and the
 * client's {@code If-Match}; the request's correlation ID; and, since M1-4, the operator's access token as
 * {@code Authorization: Bearer}. The client's cookies, {@code Authorization}, {@code Forwarded}, {@code X-Forwarded-*},
 * hop-by-hop and all other headers stay behind. The client gets the service's status, {@code Content-Type},
 * {@code Content-Length}, {@code ETag}, {@code Location} and body, and none of its other headers; the BFF's filters add
 * {@code X-Correlation-ID} and {@code Cache-Control: no-store}. The service's errors pass through unchanged. Below,
 * "Delivery" stands for whichever service the instance relays to.
 *
 * <p>The body is copied as it arrives, never held whole. Delivery's status and headers are sent on as soon as they
 * arrive, as the edge does, so a failure is answered only if it comes before them:
 *
 * <ul>
 *   <li>Before Delivery's status line: 502 if Delivery could not be reached or the connection failed, 504 if the
 *       connection or the answer took longer than its timeout ({@link UpstreamFailedException}).
 *   <li>After it, nothing can be answered any more. If Delivery's body breaks off, the client's connection is closed
 *       ({@link RelayAbortedException}). If the client goes away, the relay stops.
 * </ul>
 *
 * <p>Every relayed request logs one line: the route's name, the method, the status, the duration, the outcome and
 * whether the token was refreshed for it, with the correlation ID, and an error's class without its message. Never the
 * path, the query string, a header, a token or the body.
 */
public class ApiRelay implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ApiRelay.class);

    private static final int BUFFER_SIZE = 8192;

    /** Deep enough for any real cause chain, and an end to one that loops. */
    private static final int MAX_CAUSES = 16;

    private final String upstream;
    private final String origin;
    private final HttpClient httpClient;
    private final RestClient restClient;

    /**
     * @param upstream the service's name, for the log and the BFF's own errors: {@code Delivery} or {@code Management}
     * @param origin the service's {@code scheme://host:port}
     * @param connectTimeout the longest wait for the connection
     * @param responseTimeout the longest wait for the whole answer, body included
     * @param routing with discovery on, the origin names the service and LoadBalancer picks an instance (M1-11)
     */
    public ApiRelay(
            String upstream,
            String origin,
            Duration connectTimeout,
            Duration responseTimeout,
            DiscoveryRouting routing) {
        this.upstream = upstream;
        this.origin = origin;
        this.httpClient = HttpClient.newBuilder()
                // HTTP/1.1 only: the JDK would otherwise offer Delivery an h2c upgrade on every plain-HTTP call.
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        // On by default since Spring 7.1: it would ask Delivery for gzip and unpack the body, dropping its
        // Content-Length. The relay passes the body on as Delivery sends it, and asks for no encoding.
        requestFactory.enableCompression(false);
        // Spring applies it to the whole exchange: the status line, and then the body, which it closes on expiry.
        requestFactory.setReadTimeout(responseTimeout);
        this.restClient = routing.apply(RestClient.builder())
                .requestFactory(requestFactory)
                .build();
    }

    /**
     * Relays the request and writes Delivery's answer to the response.
     *
     * @param route the route's name, for the log
     * @param pathAndQuery Delivery's path for the route, then the query string to pass on, if any; never the path the
     *     client sent
     * @param token the operator's access token, for Delivery's {@code Authorization} header
     * @param body the request body the controller read and checked, or {@code null} for none
     * @throws UpstreamFailedException if Delivery sent no status line
     * @throws RelayAbortedException if Delivery's body broke off after its status line was sent on
     */
    public void relay(
            String route,
            String pathAndQuery,
            RelayTokens.RelayToken token,
            byte @Nullable [] body,
            HttpServletRequest request,
            HttpServletResponse response) {
        long started = System.nanoTime();
        HttpMethod method = HttpMethod.valueOf(request.getMethod());
        Relayed relayed;
        try {
            RestClient.RequestBodySpec spec = restClient
                    .method(method)
                    .uri(URI.create(origin + pathAndQuery))
                    .headers(headers -> passOn(request, token, body != null, headers));
            if (body != null) {
                spec = spec.body(body);
            }
            relayed = spec.exchange((ignored, answer) -> stream(answer, method, response));
        } catch (ResourceAccessException failure) {
            // Raised before the exchange function runs, or by it while reading the status line: either way, no
            // status line arrived. The function itself catches every later failure.
            relayed = isTimeout(failure)
                    ? new Relayed(Outcome.TIMEOUT, HttpStatus.GATEWAY_TIMEOUT.value(), ioFailure(failure))
                    : new Relayed(Outcome.UNAVAILABLE, HttpStatus.BAD_GATEWAY.value(), ioFailure(failure));
        }
        logRelayed(route, method, relayed, token.refreshed(), Duration.ofNanos(System.nanoTime() - started));
        switch (relayed.outcome()) {
            case UNAVAILABLE -> throw new UpstreamFailedException(upstream, Failure.UNAVAILABLE);
            case TIMEOUT -> throw new UpstreamFailedException(upstream, Failure.TIMEOUT);
            case BROKEN_OFF -> throw new RelayAbortedException();
            case COMPLETED, CLIENT_GONE -> {
                // Answered, or no one left to answer.
            }
        }
    }

    /**
     * The client's {@code Accept} and {@code If-Match}, the body's {@code Content-Type}, the request's correlation ID
     * and the operator's token: nothing else of the client's request.
     */
    private static void passOn(
            HttpServletRequest request, RelayTokens.RelayToken token, boolean hasBody, HttpHeaders headers) {
        for (Enumeration<String> accept = request.getHeaders(HttpHeaders.ACCEPT); accept.hasMoreElements(); ) {
            headers.add(HttpHeaders.ACCEPT, accept.nextElement());
        }
        for (Enumeration<String> ifMatch = request.getHeaders(HttpHeaders.IF_MATCH); ifMatch.hasMoreElements(); ) {
            headers.add(HttpHeaders.IF_MATCH, ifMatch.nextElement());
        }
        String contentType = request.getContentType();
        if (hasBody && contentType != null) {
            headers.set(HttpHeaders.CONTENT_TYPE, contentType);
        }
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null) {
            headers.set(CorrelationIdFilter.HEADER, correlationId);
        }
        headers.setBearerAuth(token.value());
    }

    /**
     * Sends Delivery's status and headers on at once, then copies the body as it arrives.
     *
     * @throws IOException only while reading Delivery's status line, before anything is sent on
     */
    private static Relayed stream(ClientHttpResponse upstream, HttpMethod method, HttpServletResponse response)
            throws IOException {
        int status = upstream.getStatusCode().value();
        response.setStatus(status);
        HttpHeaders headers = upstream.getHeaders();
        String contentType = headers.getFirst(HttpHeaders.CONTENT_TYPE);
        if (contentType != null) {
            response.setContentType(contentType);
        }
        long contentLength = headers.getContentLength();
        if (contentLength >= 0) {
            response.setContentLengthLong(contentLength);
        }
        for (String name : List.of(HttpHeaders.ETAG, HttpHeaders.LOCATION)) {
            String value = headers.getFirst(name);
            if (value != null) {
                response.setHeader(name, value);
            }
        }
        OutputStream client;
        try {
            // From here on, a failure can only cut the answer off: it is never a 502 after a 200 was sent.
            response.flushBuffer();
            client = response.getOutputStream();
        } catch (IOException gone) {
            abandon(upstream);
            return new Relayed(Outcome.CLIENT_GONE, status, gone.getClass().getName());
        }
        if (HttpMethod.HEAD.equals(method)) {
            return new Relayed(Outcome.COMPLETED, status, null);
        }
        return copyBody(upstream, client, status);
    }

    /** Tells a body that broke off on Delivery's side from a client that went away. */
    private static Relayed copyBody(ClientHttpResponse upstream, OutputStream client, int status) {
        byte[] buffer = new byte[BUFFER_SIZE];
        InputStream body;
        try {
            body = upstream.getBody();
        } catch (IOException failure) {
            return new Relayed(Outcome.BROKEN_OFF, status, failure.getClass().getName());
        }
        while (true) {
            int read;
            try {
                read = body.read(buffer);
            } catch (IOException failure) {
                return new Relayed(
                        Outcome.BROKEN_OFF, status, failure.getClass().getName());
            }
            if (read < 0) {
                return new Relayed(Outcome.COMPLETED, status, null);
            }
            try {
                client.write(buffer, 0, read);
                // At once: nothing waits in Tomcat's buffer while Delivery pauses between parts of its body.
                client.flush();
            } catch (IOException gone) {
                abandon(upstream);
                return new Relayed(Outcome.CLIENT_GONE, status, gone.getClass().getName());
            }
        }
    }

    /**
     * Stops Delivery's answer without reading the rest of it, which closes the connection. Spring would otherwise read
     * the rest when the exchange ends, to reuse the connection, for no one.
     */
    private static void abandon(ClientHttpResponse upstream) {
        try {
            upstream.getBody().close();
        } catch (IOException alreadyBroken) {
            // Nothing left to stop.
        }
    }

    private void logRelayed(
            String route, HttpMethod method, Relayed relayed, boolean tokenRefreshed, Duration duration) {
        Level level = relayed.outcome().failed ? Level.WARN : Level.INFO;
        LoggingEventBuilder line = log.atLevel(level)
                .addKeyValue("route", route)
                .addKeyValue("httpMethod", method.name())
                .addKeyValue("status", relayed.status())
                .addKeyValue("durationMs", duration.toMillis())
                .addKeyValue("tokenRefreshed", tokenRefreshed)
                .addKeyValue(
                        "outcome",
                        relayed.outcome().name().toLowerCase(Locale.ROOT).replace('_', '-'));
        if (relayed.errorType() != null) {
            line = line.addKeyValue("errorType", relayed.errorType());
        }
        line.log("Relayed to " + upstream);
    }

    private static boolean isTimeout(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < MAX_CAUSES; depth++, cause = cause.getCause()) {
            if (cause instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * The class of the I/O failure Spring wrapped, such as {@code java.net.ConnectException}: never a message. Its own
     * causes are the JDK's internals, such as a {@code ClosedChannelException} under a refused connection.
     */
    private static String ioFailure(ResourceAccessException failure) {
        Throwable cause = failure.getCause();
        return (cause == null ? failure : cause).getClass().getName();
    }

    /** Aborts a request still in flight, so shutdown does not wait for Delivery. */
    @Override
    public void destroy() {
        httpClient.shutdownNow();
    }

    private enum Outcome {
        COMPLETED(false),
        CLIENT_GONE(false),
        BROKEN_OFF(true),
        UNAVAILABLE(true),
        TIMEOUT(true);

        private final boolean failed;

        Outcome(boolean failed) {
            this.failed = failed;
        }
    }

    /**
     * @param status Delivery's status once its status line arrived, otherwise the BFF's 502 or 504
     * @param errorType the failure's class, or {@code null}
     */
    private record Relayed(
            Outcome outcome, int status, @Nullable String errorType) {}
}
