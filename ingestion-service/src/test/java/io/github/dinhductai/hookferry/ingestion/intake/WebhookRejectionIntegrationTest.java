package io.github.dinhductai.hookferry.ingestion.intake;

import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_ENDPOINT;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.ACTIVE_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.DELETED_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.DISABLED_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.UNKNOWN_TOKEN;
import static io.github.dinhductai.hookferry.ingestion.intake.IntakeFixtures.rows;
import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.JsonPath;
import io.github.dinhductai.hookferry.ingestion.TestDatabase;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** What Ingestion refuses (FR-12, FR-13), over real HTTP: none of it stores a row or shows the token. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class WebhookRejectionIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = TestDatabase.newContainer();

    @DynamicPropertySource
    static void dataSource(DynamicPropertyRegistry registry) {
        TestDatabase.registerDataSource(POSTGRES, registry);
    }

    private static final int ONE_MIB = 1024 * 1024;
    private static final String TOO_LARGE = "Webhook rejected: body too large";

    private final JdbcClient jdbc = TestDatabase.jdbcClient(POSTGRES);
    private final HttpClient http =
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @LocalServerPort
    private int port;

    @BeforeEach
    void threeEndpoints() {
        IntakeFixtures.resetWithThreeEndpoints(jdbc);
    }

    @AfterEach
    void nothingWasStored() {
        assertThat(rows(jdbc, "intake_event")).isZero();
        assertThat(rows(jdbc, "outbox_message")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {UNKNOWN_TOKEN, DISABLED_TOKEN, DELETED_TOKEN})
    void answersUnknownDisabledAndDeletedEndpointsAlikeWith404(String token, CapturedOutput output) throws Exception {
        HttpResponse<String> response = send("POST", "/hooks/" + token, "{}");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:endpoint-not-found");
        assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo("/hooks/***");
        assertThat(JsonPath.<String>read(response.body(), "$.correlationId"))
                .isEqualTo(response.headers().firstValue("X-Correlation-ID").orElseThrow());
        assertThat(response.body()).doesNotContain(token);
        assertThat(response.headers().map().toString()).doesNotContain(token);
        assertThat(output).doesNotContain(token);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT", "PATCH", "DELETE", "OPTIONS"})
    void answersEveryOtherMethodWith405BeforeLookingAtTheToken(String method) throws Exception {
        for (String token : new String[] {ACTIVE_TOKEN, UNKNOWN_TOKEN}) {
            HttpResponse<String> response = send(method, "/hooks/" + token, "a=1");

            assertThat(response.statusCode()).isEqualTo(405);
            assertThat(response.headers().firstValue("Allow")).hasValue("POST");
            assertThat(JsonPath.<String>read(response.body(), "$.type"))
                    .isEqualTo("urn:hookferry:problem:method-not-allowed");
            assertThat(JsonPath.<String>read(response.body(), "$.instance")).isEqualTo("/hooks/***");
            assertThat(response.body()).doesNotContain(token);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POST", "PUT", "TRACE"})
    void answersACorsPreflightWith405AndNoCorsHeaders(String requestedMethod) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(uri("/hooks/" + ACTIVE_TOKEN))
                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                        .header("Origin", "https://test-only-origin.example")
                        .header("Access-Control-Request-Method", requestedMethod)
                        .header("Access-Control-Request-Headers", "content-type")
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.headers().firstValue("Allow")).hasValue("POST");
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:method-not-allowed");
        assertThat(response.body()).doesNotContain(ACTIVE_TOKEN);
        assertThat(response.headers().map().keySet())
                .noneMatch(name -> name.toLowerCase(Locale.ROOT).startsWith("access-control-"));
    }

    @Test
    void answersHeadWith405() throws Exception {
        HttpResponse<String> response = send("HEAD", "/hooks/" + ACTIVE_TOKEN, null);

        assertThat(response.statusCode()).isEqualTo(405);
        assertThat(response.headers().firstValue("Allow")).hasValue("POST");
    }

    @Test
    void answersTraceWith405WithoutEchoingTheRequest() throws Exception {
        RawHttp.Response response = RawHttp.exchange(
                port,
                "TRACE /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\n"
                        + "Authorization: Bearer test-only-header-secret\r\nConnection: close\r\n",
                new byte[0]);

        assertThat(response.status()).isEqualTo(405);
        assertThat(response.body()).doesNotContain(ACTIVE_TOKEN, "test-only-header-secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/hooks/", "/hooks/" + ACTIVE_TOKEN + "/extra", "/hooks"})
    void answersPathsWithoutOneTokenWith404AndNoPathInTheDetail(String path) throws Exception {
        HttpResponse<String> response = send("POST", path, "{}");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).doesNotContain(ACTIVE_TOKEN, "/hooks/test");
    }

    @Test
    void logsNoTokenForAPathWithAnExtraSegment(CapturedOutput output) throws Exception {
        HttpResponse<String> response = send("POST", "/hooks/" + ACTIVE_TOKEN + "/extra", "{}");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(output).doesNotContain(ACTIVE_TOKEN);
    }

    @Test
    void logsNoTokenForARequestTargetTomcatRefuses(CapturedOutput output) throws Exception {
        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + "?filter={a|b} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n"
                        + "Connection: close\r\n",
                new byte[0]);

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.body()).doesNotContain(ACTIVE_TOKEN);
        assertThat(output).doesNotContain(ACTIVE_TOKEN);
    }

    @Test
    void refusesADeclaredBodyOneByteOverTheLimit(CapturedOutput output) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(uri("/hooks/" + ACTIVE_TOKEN))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[ONE_MIB + 1]))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(JsonPath.<String>read(response.body(), "$.type"))
                .isEqualTo("urn:hookferry:problem:payload-too-large");
        assertThat(JsonPath.<String>read(response.body(), "$.detail"))
                .isEqualTo("The body is larger than the limit of 1048576 bytes.");
        assertThat(output.getOut().lines().filter(line -> line.contains(TOO_LARGE)))
                .singleElement()
                .asString()
                .contains("\"endpointId\":\"" + ACTIVE_ENDPOINT + "\"", "\"declaredLength\":true");
    }

    @Test
    void refusesADeclaredLengthOverTheLimitBeforeTheBodyIsSent() throws Exception {
        // The head announces 2 MiB and no byte of the body follows: the answer can only come from the header.
        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + (2 * ONE_MIB)
                        + "\r\n",
                new byte[0]);

        assertThat(response.status()).isEqualTo(413);
    }

    @Test
    void refusesAChunkedBodyOneByteOverTheLimit(CapturedOutput output) throws Exception {
        RawHttp.Response response = RawHttp.exchange(
                port,
                "POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n"
                        + "Connection: close\r\n",
                RawHttp.chunked(new byte[ONE_MIB + 1]));

        assertThat(response.status()).isEqualTo(413);
        assertThat(output).contains(TOO_LARGE, "\"declaredLength\":false");
    }

    @Test
    void refusesAChunkedStreamOnceItPassesTheLimitWithoutWaitingForTheRest() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\n"
                            + "Transfer-Encoding: chunked\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            // 1.5 MiB of an endless stream: the sender is still sending when the answer is due.
            byte[] chunks = RawHttp.chunked(new byte[ONE_MIB + ONE_MIB / 2]);
            out.write(chunks, 0, chunks.length - "0\r\n\r\n".length());
            out.flush();

            RawHttp.Response response = RawHttp.read(socket.getInputStream());

            assertThat(response.status()).isEqualTo(413);
        }
    }

    @Test
    void storesNothingWhileAStreamFarOverTheLimitIsStillBeingSent() throws Exception {
        // 8 MiB, more than Tomcat swallows after an early answer: it may close the connection before the client
        // reads the 413, so only what follows is certain: nothing is stored and the service keeps answering.
        CompletableFuture<Integer> status = CompletableFuture.supplyAsync(() -> {
            try (Socket socket = new Socket("127.0.0.1", port)) {
                socket.setSoTimeout(15_000);
                OutputStream out = socket.getOutputStream();
                out.write(("POST /hooks/" + ACTIVE_TOKEN + " HTTP/1.1\r\nHost: localhost\r\n"
                                + "Transfer-Encoding: chunked\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
                out.write(RawHttp.chunked(new byte[8 * ONE_MIB]));
                out.flush();
                return RawHttp.read(socket.getInputStream()).status();
            } catch (IOException connectionClosedEarly) {
                return -1;
            }
        });

        assertThat(status.get(30, TimeUnit.SECONDS)).isIn(413, -1);
        assertThat(send("GET", "/actuator/health", null).statusCode()).isEqualTo(200);
    }

    @Test
    void looksAtTheTokenBeforeTheSize() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(uri("/hooks/" + UNKNOWN_TOKEN))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[ONE_MIB + 1]))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest.BodyPublisher publisher =
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
        return http.send(
                HttpRequest.newBuilder(uri(path))
                        .method(method, publisher)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }
}
