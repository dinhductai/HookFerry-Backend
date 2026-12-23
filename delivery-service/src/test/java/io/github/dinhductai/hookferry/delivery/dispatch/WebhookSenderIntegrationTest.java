package io.github.dinhductai.hookferry.delivery.dispatch;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The sender against a real HTTP server: WireMock for answers, delays and faults, and a plain socket server for the
 * exact request bytes, a response that stops half way and whether the client closed its connection.
 */
class WebhookSenderIntegrationTest {

    @RegisterExtension
    static final WireMockExtension DESTINATION = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort().dynamicHttpsPort())
            .build();

    /**
     * WireMock listens on 127.0.0.1 only. The system resolver may also answer ::1 for localhost, and the client tries
     * the next address after any failure to connect, a refused TLS handshake included, so it would report the last
     * address's failure. Resolving localhost to 127.0.0.1 alone keeps every test about one address on every machine.
     */
    static final DnsResolver LOCALHOST_IPV4 = new DnsResolver() {
        @Override
        public InetAddress[] resolve(String host) throws java.net.UnknownHostException {
            return new InetAddress[] {InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1})};
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
    };

    private static final Duration DEADLINE = Duration.ofSeconds(1);
    private static final List<Header> HEADERS = List.of(
            new Header("Content-Type", "application/octet-stream"),
            new Header("X-Test-Only", "first"),
            new Header("X-Test-Only", "second"),
            new Header("X-HookFerry-Attempt", "1"));

    private final WebhookSender sender = new WebhookSender(Duration.ofMillis(500), LOCALHOST_IPV4);

    @AfterEach
    void closeTheClient() {
        sender.close();
    }

    @Test
    void postsTheExactBodyAndHeadersToTheDestinationsOwnPathAndQuery() throws Exception {
        byte[] body = everyByteValue();
        DESTINATION.stubFor(post(urlEqualTo("/hooks/a%20b?token=t%2B1"))
                .willReturn(aResponse().withStatus(204).withHeader("X-Test-Response", "yes")));

        AttemptResult result = sender.send(destination("/hooks/a%20b?token=t%2B1"), HEADERS, body, DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
        assertThat(result.statusCode()).isEqualTo(204);
        assertThat(result.durationMillis()).isNotNull().isBetween(0, 1000);
        assertThat(result.responseHeaders()).contains(List.of("x-test-response", "yes"));
        assertThat(result.responseExcerpt()).isEmpty();
        assertThat(result.errorDetail()).isNull();
        LoggedRequest received = onlyRequest();
        assertThat(received.getBody()).isEqualTo(body);
        assertThat(received.getHeader("Content-Type")).isEqualTo("application/octet-stream");
        assertThat(received.getHeaders().getHeader("X-Test-Only").values()).containsExactly("first", "second");
        assertThat(received.getHeader("Content-Length")).isEqualTo(Integer.toString(body.length));
    }

    @Test
    void writesHttp11WithNoHeaderBeyondTheGivenOnesAndTheClientsOwnFour() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((server, in, out) -> {
            server.readRequest(in);
            RawHttpServer.write(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
        })) {
            sender.send(
                    URI.create("http://localhost:" + raw.port() + "/hook?x=1"), HEADERS, new byte[] {1, 2}, DEADLINE);

            List<String> lines = List.of(raw.heads().getFirst().split("\r\n"));
            assertThat(lines.getFirst()).isEqualTo("POST /hook?x=1 HTTP/1.1");
            assertThat(lines.subList(1, lines.size()).stream()
                            .map(line -> line.substring(0, line.indexOf(':')))
                            .toList())
                    .containsExactlyInAnyOrder(
                            "Content-Length",
                            "Host",
                            "Connection",
                            "User-Agent",
                            "Content-Type",
                            "X-Test-Only",
                            "X-Test-Only",
                            "X-HookFerry-Attempt");
            // The given lines go first, in their own order; the client adds its own after them.
            assertThat(lines.subList(1, 5))
                    .containsExactly(
                            "Content-Type: application/octet-stream",
                            "X-Test-Only: first",
                            "X-Test-Only: second",
                            "X-HookFerry-Attempt: 1");
            assertThat(lines).contains("Connection: keep-alive", "Content-Length: 2");
        }
    }

    @Test
    void recordsAnErrorStatusWithTheResponseExcerptAndHeaders() throws Exception {
        DESTINATION.stubFor(post(anyUrl())
                .willReturn(aResponse()
                        .withStatus(500)
                        .withHeader("Content-Type", "text/plain")
                        .withBody("test-only failure")));

        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.HTTP_ERROR);
        assertThat(result.statusCode()).isEqualTo(500);
        assertThat(result.responseExcerpt()).asString().isEqualTo("test-only failure");
        assertThat(result.responseHeaders()).contains(List.of("content-type", "text/plain"));
        assertThat(result.errorDetail()).isNull();
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    void neverFollowsARedirect() throws Exception {
        DESTINATION.stubFor(post(urlEqualTo("/hook"))
                .willReturn(aResponse()
                        .withStatus(302)
                        .withHeader("Location", destination("/elsewhere").toString())));
        DESTINATION.stubFor(
                post(urlEqualTo("/elsewhere")).willReturn(aResponse().withStatus(200)));

        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[] {1}, DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.HTTP_ERROR);
        assertThat(result.statusCode()).isEqualTo(302);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl())))
                .singleElement()
                .extracting(LoggedRequest::getUrl)
                .isEqualTo("/hook");
    }

    @Test
    void reportsAConnectionThatCannotBeOpened() throws Exception {
        int closedPort;
        try (ServerSocket probe = new ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }

        AttemptResult result =
                sender.send(URI.create("http://localhost:" + closedPort + "/"), HEADERS, new byte[0], DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.CONNECTION_ERROR);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.CONNECT_FAILED);
        assertThat(result.statusCode()).isNull();
        assertThat(result.responseExcerpt()).isNull();
    }

    @Test
    void stopsWaitingForLateResponseHeadersAtTheDeadline() throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(5000)));

        long started = System.nanoTime();
        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], DEADLINE);

        assertThat(elapsedMillis(started)).isBetween(900L, 2500L);
        assertThat(result.outcome()).isEqualTo(AttemptOutcome.TIMEOUT);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.RESPONSE_TIMEOUT);
        assertThat(result.durationMillis()).isBetween(900, 2500);
    }

    @Test
    void letsTheStatusDecideWhenTheBodyIsStillArrivingAtTheDeadline() throws Exception {
        DESTINATION.stubFor(post(anyUrl())
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("0123456789".repeat(10))
                        .withChunkedDribbleDelay(10, 5000)));

        long started = System.nanoTime();
        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], DEADLINE);

        assertThat(elapsedMillis(started)).isBetween(900L, 2500L);
        assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.RESPONSE_BODY_TIMEOUT);
        assertThat(result.responseExcerpt()).hasSizeLessThan(100);
    }

    @Test
    void keepsOnlyTheFirst16KibOfALargeBody() throws Exception {
        byte[] large = new byte[1024 * 1024];
        new Random(7).nextBytes(large);
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(400).withBody(large)));

        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.HTTP_ERROR);
        assertThat(result.responseExcerpt()).isEqualTo(Arrays.copyOf(large, ResponseCapture.EXCERPT_LIMIT));
        assertThat(result.errorDetail()).isNull();
    }

    @Test
    void returnsOnceTheExcerptIsFullAndClosesTheConnectionWithoutAwaitingTheRest() throws Exception {
        WebhookSender patient = new WebhookSender(Duration.ofSeconds(1), LOCALHOST_IPV4);
        try (patient;
                RawHttpServer raw = new RawHttpServer((server, in, out) -> {
                    server.readRequest(in);
                    RawHttpServer.write(out, "HTTP/1.1 200 OK\r\nContent-Length: 104857600\r\n\r\n");
                    out.write(new byte[64 * 1024]);
                    out.flush();
                    server.awaitClientClose(in);
                })) {
            long started = System.nanoTime();
            AttemptResult result = patient.send(
                    URI.create("http://localhost:" + raw.port() + "/"), HEADERS, new byte[0], Duration.ofSeconds(10));

            assertThat(elapsedMillis(started)).isLessThan(3000L);
            assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
            assertThat(result.responseExcerpt()).hasSize(ResponseCapture.EXCERPT_LIMIT);
            assertThat(result.errorDetail()).isNull();
            assertThat(raw.clientClosed().await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void waitsAsLongAsEachRequestsOwnTimeout() throws Exception {
        DESTINATION.stubFor(
                post(anyUrl()).willReturn(aResponse().withStatus(200).withFixedDelay(1500)));

        for (int seconds : List.of(30, 1, 30)) {
            AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], Duration.ofSeconds(seconds));

            assertThat(result.outcome())
                    .as("%d s", seconds)
                    .isEqualTo(seconds == 1 ? AttemptOutcome.TIMEOUT : AttemptOutcome.SUCCEEDED);
        }
    }

    @Test
    void closesTheConnectionOfAnExchangeThatTimedOut() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((server, in, out) -> {
            server.readRequest(in);
            server.awaitClientClose(in);
        })) {
            AttemptResult result =
                    sender.send(URI.create("http://localhost:" + raw.port() + "/"), HEADERS, new byte[0], DEADLINE);

            assertThat(result.outcome()).isEqualTo(AttemptOutcome.TIMEOUT);
            assertThat(raw.clientClosed().await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void cancelsTheExchangeWhenTheWorkerIsInterrupted() throws Exception {
        WebhookSender patient = new WebhookSender(Duration.ofSeconds(1), LOCALHOST_IPV4);
        try (patient;
                RawHttpServer raw = new RawHttpServer((server, in, out) -> {
                    server.readRequest(in);
                    server.awaitClientClose(in);
                })) {
            CompletableFuture<Throwable> thrown = new CompletableFuture<>();
            Thread worker = Thread.ofPlatform().start(() -> {
                try {
                    patient.send(
                            URI.create("http://localhost:" + raw.port() + "/"),
                            HEADERS,
                            new byte[0],
                            Duration.ofSeconds(30));
                    thrown.complete(null);
                } catch (Throwable e) {
                    thrown.complete(e);
                }
            });
            awaitRequests(raw, 1);

            worker.interrupt();

            assertThat(thrown.get(5, TimeUnit.SECONDS)).isInstanceOf(InterruptedException.class);
            assertThat(raw.clientClosed().await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONNECTION_RESET_BY_PEER", "EMPTY_RESPONSE", "RANDOM_DATA_THEN_CLOSE"})
    void sendsALostRequestOnlyOnce(String fault) throws Exception {
        DESTINATION.stubFor(post(anyUrl()).willReturn(aResponse().withFault(Fault.valueOf(fault))));

        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[] {1}, DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.CONNECTION_ERROR);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.CONNECTION_LOST);
        Thread.sleep(300);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).hasSize(1);
    }

    @Test
    void neverRepeatsAPostOnAReusedConnectionThatTheDestinationClosed() throws Exception {
        try (RawHttpServer raw = new RawHttpServer((server, in, out) -> {
            server.readRequest(in);
            RawHttpServer.write(out, "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
            // The second request on the kept-alive connection is read in full, then the connection closes unanswered.
            server.readRequest(in);
        })) {
            URI destination = URI.create("http://localhost:" + raw.port() + "/");
            assertThat(sender.send(destination, HEADERS, new byte[] {1}, DEADLINE)
                            .outcome())
                    .isEqualTo(AttemptOutcome.SUCCEEDED);

            AttemptResult second = sender.send(destination, HEADERS, new byte[] {2}, DEADLINE);

            assertThat(second.outcome()).isEqualTo(AttemptOutcome.CONNECTION_ERROR);
            assertThat(second.errorDetail()).isEqualTo(ErrorDetail.CONNECTION_LOST);
            Thread.sleep(300);
            assertThat(raw.heads()).hasSize(2);
            assertThat(raw.connections()).isEqualTo(1);
        }
    }

    @Test
    void letsTheStatusDecideWhenTheBodyBreaksAfterTheHeaders() throws Exception {
        DESTINATION.stubFor(post(anyUrl()).willReturn(aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK)));

        AttemptResult result = sender.send(destination("/hook"), HEADERS, new byte[0], DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.RESPONSE_BODY_FAILED);
    }

    @Test
    void verifiesTheDestinationsCertificate() throws Exception {
        URI selfSigned =
                URI.create("https://localhost:" + DESTINATION.getRuntimeInfo().getHttpsPort() + "/hook");

        AttemptResult result = sender.send(selfSigned, HEADERS, new byte[0], DEADLINE);

        assertThat(result.outcome()).isEqualTo(AttemptOutcome.CONNECTION_ERROR);
        assertThat(result.errorDetail()).isEqualTo(ErrorDetail.TLS_CERTIFICATE_INVALID);
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void refusesARequestTheClientCannotBuildAndSendsNothing() throws Exception {
        AttemptResult result = sender.send(
                destination("/hook"), List.of(new Header("Host", "elsewhere.example")), new byte[0], DEADLINE);

        assertThat(result).isEqualTo(AttemptResult.blocked(ErrorDetail.UNSENDABLE_REQUEST));
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    private static URI destination(String pathAndQuery) {
        return URI.create("http://localhost:" + DESTINATION.getPort() + pathAndQuery);
    }

    private static LoggedRequest onlyRequest() {
        List<LoggedRequest> requests = DESTINATION.findAll(anyRequestedFor(anyUrl()));
        assertThat(requests).hasSize(1);
        return requests.getFirst();
    }

    private static byte[] everyByteValue() {
        byte[] body = new byte[512];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }
        return body;
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static void awaitRequests(RawHttpServer raw, int count) {
        await().atMost(Duration.ofSeconds(5)).until(() -> raw.heads().size() == count);
    }
}
