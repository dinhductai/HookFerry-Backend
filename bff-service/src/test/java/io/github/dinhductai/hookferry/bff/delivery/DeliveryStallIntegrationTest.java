package io.github.dinhductai.hookferry.bff.delivery;

import static io.github.dinhductai.hookferry.bff.delivery.ScriptedDelivery.writeChunk;
import static io.github.dinhductai.hookferry.bff.delivery.ScriptedDelivery.writeChunkedHead;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A body that stalls: Delivery sends its 200 and part of the body, then nothing more, with the connection open, for
 * longer than the response timeout. Delivery ends nothing until the client has finished, so only the BFF's deadline
 * can end the answer, and the client must see it fail rather than a shorter body that looks whole.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class DeliveryStallIntegrationTest {

    private static final ScriptedDelivery DELIVERY = startDelivery();

    private static final String EVENTS = "/api/delivery/events";

    /** Shorter than the default 30 s, so the test is quick. */
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(1);

    /** How long the client waits before the test fails: the BFF never cut the answer off. */
    private static final Duration CLIENT_PATIENCE = Duration.ofSeconds(10);

    /** Larger than Tomcat's 8 KB response buffer and the relay's 8 KB blocks. */
    private static final int PART_SIZE = 64 * 1024;

    @DynamicPropertySource
    static void delivery(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.delivery.url", DELIVERY::baseUrl);
        registry.add("hookferry.delivery.response-timeout", () -> RESPONSE_TIMEOUT.toMillis() + "ms");
    }

    @AfterAll
    static void stopDelivery() throws IOException {
        DELIVERY.close();
    }

    @LocalServerPort
    private int port;

    /** Signed in once for the class: every relayed request needs a session from M1-3. */
    private static TestKeycloak.Browser browser;

    @org.junit.jupiter.api.BeforeEach
    void signIn() throws Exception {
        if (browser == null) {
            browser = TestKeycloak.browser(port);
        }
    }

    /**
     * The client gets the 200 and the part Delivery sent, then a failure once the deadline has passed. With
     * {@code chunked}, the last chunk never comes; with a {@code Content-Length}, fewer bytes than it names.
     */
    @ParameterizedTest
    @ValueSource(strings = {"chunked", "length"})
    void cutsTheAnswerOffWhenDeliveryStallsMidBody(String framing, CapturedOutput output) throws Exception {
        byte[] part = filled(PART_SIZE, 'a');
        CountDownLatch clientDone = new CountDownLatch(1);
        CountDownLatch deliveryDone = new CountDownLatch(1);
        AtomicBoolean stalledUntilClientDone = new AtomicBoolean();
        DELIVERY.answerWith(out -> {
            try {
                if (framing.equals("chunked")) {
                    writeChunkedHead(out);
                    writeChunk(out, part);
                } else {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + 2 * PART_SIZE
                                    + "\r\n\r\n")
                            .getBytes(US_ASCII));
                    out.write(part);
                    out.flush();
                }
                // Returning would close the connection, so the script waits until the client has its answer.
                stalledUntilClientDone.set(clientDone.await(30, TimeUnit.SECONDS));
            } finally {
                deliveryDone.countDown();
            }
        });

        long started = System.nanoTime();
        try {
            assertTimeoutPreemptively(CLIENT_PATIENCE, () -> {
                try (HttpClient client = HttpClient.newHttpClient()) {
                    HttpResponse<InputStream> response = client.send(
                            browser.apply(HttpRequest.newBuilder(bff(EVENTS)))
                                    .header(CorrelationIdFilter.HEADER, "stall-" + framing)
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
                    assertThat(response.statusCode()).isEqualTo(200);
                    try (InputStream body = response.body()) {
                        assertThat(Arrays.equals(body.readNBytes(PART_SIZE), part))
                                .isTrue();
                        assertThatExceptionOfType(IOException.class)
                                .isThrownBy(body::readAllBytes)
                                .isNotInstanceOf(HttpTimeoutException.class);
                    }
                }
            });
        } finally {
            clientDone.countDown();
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

        assertThat(elapsed).isGreaterThanOrEqualTo(RESPONSE_TIMEOUT);
        assertThat(deliveryDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(stalledUntilClientDone).isTrue();
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(output.getOut())
                        .contains("\"outcome\":\"broken-off\"")
                        .contains("\"correlationId\":\"stall-" + framing + "\""));
        assertThat(output.getOut()).doesNotContain(DELIVERY.baseUrl());
    }

    private URI bff(String pathAndQuery) {
        return URI.create("http://127.0.0.1:" + port + pathAndQuery);
    }

    private static ScriptedDelivery startDelivery() {
        try {
            return new ScriptedDelivery();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static byte[] filled(int size, char value) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }
}
