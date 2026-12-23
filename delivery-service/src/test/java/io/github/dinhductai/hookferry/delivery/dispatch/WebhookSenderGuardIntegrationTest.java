package io.github.dinhductai.hookferry.delivery.dispatch;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The sender with its SSRF guard (M1-6) against a WireMock on 127.0.0.1: what the guard refuses never reaches it,
 * and what it allows reaches exactly the address it checked.
 */
class WebhookSenderGuardIntegrationTest {

    @RegisterExtension
    static final WireMockExtension DESTINATION = WireMockExtension.newInstance()
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    private static final List<Header> HEADERS = List.of(new Header("Content-Type", "application/json"));
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final byte[] BODY = "{}".getBytes();

    @BeforeEach
    void answerEveryPost() {
        DESTINATION.stubFor(post(anyUrl()).willReturn(aResponse().withStatus(204)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "127.0.0.1", "[::1]", "127.1"})
    void blocksALoopbackDestinationByDefaultAndSendsNothing(String host) throws Exception {
        try (WebhookSender sender = sender(new DestinationGuard(false))) {
            AttemptResult result = sender.send(destination(host), HEADERS, BODY, TIMEOUT);

            assertThat(result).isEqualTo(AttemptResult.blocked(ErrorDetail.DESTINATION_BLOCKED));
        }
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void blocksAHostWhoseAnswerMixesAPublicAndAPrivateAddress() throws Exception {
        DestinationGuard mixed =
                new DestinationGuard(false, host -> new InetAddress[] {address("8.8.8.8"), address("127.0.0.1")});

        try (WebhookSender sender = sender(mixed)) {
            AttemptResult result = sender.send(destination("mixed.test"), HEADERS, BODY, TIMEOUT);

            assertThat(result).isEqualTo(AttemptResult.blocked(ErrorDetail.DESTINATION_BLOCKED));
        }
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl()))).isEmpty();
    }

    @Test
    void blocksTheMetadataAddressEvenWhenPrivateDestinationsAreAllowed() throws Exception {
        DestinationGuard metadata = new DestinationGuard(true, host -> new InetAddress[] {address("169.254.169.254")});

        try (WebhookSender sender = sender(metadata)) {
            assertThat(sender.send(destination("metadata.test"), HEADERS, BODY, TIMEOUT))
                    .isEqualTo(AttemptResult.blocked(ErrorDetail.DESTINATION_BLOCKED));
        }
    }

    @Test
    void connectsToTheAddressTheGuardCheckedAndKeepsTheNameForTheRequest() throws Exception {
        DestinationGuard mapped = new DestinationGuard(true, host -> {
            assertThat(host).isEqualTo("hooks.test");
            return new InetAddress[] {address("127.0.0.1")};
        });

        try (WebhookSender sender = sender(mapped)) {
            AttemptResult result = sender.send(destination("hooks.test"), HEADERS, BODY, TIMEOUT);

            assertThat(result.outcome()).isEqualTo(AttemptOutcome.SUCCEEDED);
            assertThat(result.statusCode()).isEqualTo(204);
        }
        assertThat(DESTINATION.findAll(anyRequestedFor(anyUrl())))
                .singleElement()
                .satisfies(request ->
                        assertThat(request.getHeader("Host")).isEqualTo("hooks.test:" + DESTINATION.getPort()));
    }

    @Test
    void reportsAHostWithoutAnAddressAsADnsFailure() throws Exception {
        DestinationGuard unresolved = new DestinationGuard(false, host -> {
            throw new UnknownHostException(host);
        });

        try (WebhookSender sender = sender(unresolved)) {
            AttemptResult result = sender.send(destination("missing.test"), HEADERS, BODY, TIMEOUT);

            assertThat(result.outcome()).isEqualTo(AttemptOutcome.CONNECTION_ERROR);
            assertThat(result.errorDetail()).isEqualTo(ErrorDetail.DNS_FAILED);
            assertThat(result.statusCode()).isNull();
        }
    }

    private static WebhookSender sender(DestinationGuard guard) {
        return new WebhookSender(Duration.ofMillis(500), guard);
    }

    private static URI destination(String host) {
        return URI.create("http://" + host + ":" + DESTINATION.getPort() + "/hook");
    }

    private static InetAddress address(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }
}
