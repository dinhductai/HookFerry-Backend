package io.github.dinhductai.hookferry.bff.delivery;

import static io.github.dinhductai.hookferry.bff.delivery.ScriptedDelivery.writeChunk;
import static io.github.dinhductai.hookferry.bff.delivery.ScriptedDelivery.writeChunkedHead;
import static io.github.dinhductai.hookferry.bff.delivery.ScriptedDelivery.writeLastChunk;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import io.github.dinhductai.hookferry.bff.TestKeycloak;
import io.github.dinhductai.hookferry.bff.correlation.CorrelationIdFilter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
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
 * Bodies through the BFF, against a {@link ScriptedDelivery}: a body passed on while Delivery still holds part of it
 * back, a body that breaks off after the status line, and a client that hangs up.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class DeliveryStreamingIntegrationTest {

    private static final ScriptedDelivery DELIVERY = startDelivery();

    private static final String EVENTS = "/api/delivery/events";

    /** Larger than Tomcat's 8 KB response buffer and the relay's 8 KB blocks. */
    private static final int PART_SIZE = 256 * 1024;

    @DynamicPropertySource
    static void delivery(DynamicPropertyRegistry registry) {
        TestKeycloak.register(registry);
        registry.add("hookferry.delivery.url", DELIVERY::baseUrl);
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
     * Delivery sends the first part of the body, then holds the second back until the client has every byte of the
     * first: the BFF passes each part on as it arrives, never holding the body whole.
     */
    @Test
    void passesEachPartOfTheBodyOnAsItArrives(CapturedOutput output) throws Exception {
        byte[] first = filled(PART_SIZE, 'a');
        byte[] second = filled(PART_SIZE, 'b');
        CountDownLatch clientHasFirstPart = new CountDownLatch(1);
        AtomicBoolean heldBackUntilClientHadFirstPart = new AtomicBoolean();
        DELIVERY.answerWith(out -> {
            writeChunkedHead(out);
            writeChunk(out, first);
            heldBackUntilClientHadFirstPart.set(clientHasFirstPart.await(10, TimeUnit.SECONDS));
            writeChunk(out, second);
            writeLastChunk(out);
        });

        byte[] received;
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<InputStream> response = client.send(
                    browser.apply(HttpRequest.newBuilder(bff(EVENTS)))
                            .header(CorrelationIdFilter.HEADER, "stream-1")
                            .build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            try (InputStream body = response.body()) {
                byte[] firstReceived = body.readNBytes(PART_SIZE);
                clientHasFirstPart.countDown();
                byte[] secondReceived = body.readAllBytes();
                received = concat(firstReceived, secondReceived);
            }
        }

        assertThat(heldBackUntilClientHadFirstPart).isTrue();
        assertThat(Arrays.equals(received, concat(first, second))).isTrue();
        assertThat(output.getOut()).contains("\"outcome\":\"completed\"").contains("\"correlationId\":\"stream-1\"");
    }

    /**
     * The 200 is already on its way when Delivery's body breaks off: the client must see the answer fail, never a
     * shorter body that looks whole. With {@code chunked}, the BFF's own answer has no length either, so only a closed
     * connection can show it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"chunked", "length"})
    void closesTheClientsConnectionWhenDeliverysBodyBreaksOff(String framing, CapturedOutput output) {
        DELIVERY.answerWith(out -> {
            if (framing.equals("chunked")) {
                writeChunkedHead(out);
                writeChunk(out, filled(PART_SIZE, 'a'));
            } else {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + 4 * PART_SIZE
                                + "\r\n\r\n")
                        .getBytes(US_ASCII));
                out.write(filled(PART_SIZE, 'a'));
                out.flush();
            }
            Thread.sleep(200);
            // Returning closes the connection, mid-body.
        });

        assertThatExceptionOfType(IOException.class).isThrownBy(() -> {
            try (HttpClient client = HttpClient.newHttpClient()) {
                client.send(
                        browser.apply(HttpRequest.newBuilder(bff(EVENTS)))
                                .header(CorrelationIdFilter.HEADER, "cut-" + framing)
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
            }
        });

        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(output.getOut())
                        .contains("\"outcome\":\"broken-off\"")
                        .contains("\"correlationId\":\"cut-" + framing + "\""));
        assertThat(output.getOut()).doesNotContain(DELIVERY.baseUrl());
    }

    /**
     * The client reads a little and hangs up while Delivery is still sending 32 MB: the relay says why, and cuts
     * Delivery off rather than reading the rest for no one.
     */
    @Test
    void stopsAndCutsDeliveryOffWhenTheClientGoesAway(CapturedOutput output) throws Exception {
        CountDownLatch clientGone = new CountDownLatch(1);
        AtomicBoolean deliveryCutOff = new AtomicBoolean();
        CountDownLatch deliveryDone = new CountDownLatch(1);
        DELIVERY.answerWith(out -> {
            try {
                writeChunkedHead(out);
                writeChunk(out, filled(PART_SIZE, 'a'));
                clientGone.await(10, TimeUnit.SECONDS);
                for (int i = 0; i < 128; i++) {
                    writeChunk(out, filled(PART_SIZE, 'b'));
                }
                writeLastChunk(out);
            } catch (IOException cutOff) {
                deliveryCutOff.set(true);
            } finally {
                deliveryDone.countDown();
            }
        });

        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + EVENTS + " HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Correlation-ID: gone-1\r\n"
                            + browser.headerLines() + "\r\n")
                    .getBytes(US_ASCII));
            out.flush();
            assertThat(socket.getInputStream().readNBytes(1024)).hasSize(1024);
        }
        clientGone.countDown();

        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(output.getOut())
                        .contains("\"outcome\":\"client-gone\"")
                        .contains("\"correlationId\":\"gone-1\""));
        assertThat(deliveryDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(deliveryCutOff).isTrue();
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

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }
}
