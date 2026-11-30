package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.UnsendableHeaderException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OutgoingHeadersTest {

    private static final UUID EVENT = UUID.fromString("5c000000-0000-4000-8000-000000000003");
    private static final UUID RUN = UUID.fromString("5d000000-0000-4000-8000-000000000004");

    @Test
    void keepsTheOtherHeadersInTheirOrderWithDuplicatesAndAddsHookFerrysFourOnce() {
        List<Header> outgoing = OutgoingHeaders.forAttempt(
                List.of(
                        List.of("Content-Type", "application/octet-stream"),
                        List.of("X-Test-Only", "first"),
                        List.of("User-Agent", "test-only-agent/1.0"),
                        List.of("X-Test-Only", "second")),
                EVENT,
                RUN,
                2,
                "INITIAL");

        assertThat(outgoing)
                .containsExactly(
                        new Header("Content-Type", "application/octet-stream"),
                        new Header("X-Test-Only", "first"),
                        new Header("User-Agent", "test-only-agent/1.0"),
                        new Header("X-Test-Only", "second"),
                        new Header("X-HookFerry-Event-Id", EVENT.toString()),
                        new Header("X-HookFerry-Run-Id", RUN.toString()),
                        new Header("X-HookFerry-Attempt", "2"),
                        new Header("X-HookFerry-Run-Kind", "INITIAL"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Connection",
                "Keep-Alive",
                "Proxy-Authenticate",
                "Proxy-Authorization",
                "Proxy-Connection",
                "TE",
                "Trailer",
                "Transfer-Encoding",
                "Upgrade",
                "HTTP2-Settings",
                "Host",
                "Content-Length",
                "Expect",
                "X-Correlation-ID",
                "traceparent",
                "tracestate",
                "baggage",
                "Cookie"
            })
    void removesHopByHopClientSetTracingAndCookieHeadersWhateverTheirCase(String name) {
        for (String spelling : List.of(name, name.toLowerCase(), name.toUpperCase())) {
            List<Header> outgoing = OutgoingHeaders.forAttempt(
                    List.of(List.of(spelling, "test-only-value"), List.of("X-Kept", "yes")), EVENT, RUN, 1, "INITIAL");

            assertThat(names(outgoing)).doesNotContain(spelling).startsWith("X-Kept");
        }
    }

    @Test
    void removesEveryHeaderAConnectionHeaderNamesAcrossLinesAndCase() {
        List<Header> outgoing = OutgoingHeaders.forAttempt(
                List.of(
                        List.of("connection", " X-Hop-One , ,x-hop-two"),
                        List.of("X-Hop-One", "removed"),
                        List.of("Content-Type", "text/plain"),
                        List.of("X-HOP-TWO", "removed"),
                        List.of("CONNECTION", "Content-Type"),
                        List.of("X-Kept", "yes")),
                EVENT,
                RUN,
                1,
                "INITIAL");

        // Content-Type is named by a Connection header, so it is removed and never added back.
        assertThat(names(outgoing))
                .containsExactly(
                        "X-Kept",
                        "X-HookFerry-Event-Id",
                        "X-HookFerry-Run-Id",
                        "X-HookFerry-Attempt",
                        "X-HookFerry-Run-Kind");
    }

    @Test
    void removesEveryCookieLineWhateverItsCaseOrValue() {
        List<Header> outgoing = OutgoingHeaders.forAttempt(
                List.of(
                        List.of("Cookie", "test_only_session=test-only-secret"),
                        List.of("X-Kept", "yes"),
                        List.of("cookie", "a=1; b=2"),
                        List.of("COOKIE", ""),
                        // A value the client could not send: removed, not refused.
                        List.of("cOoKiE", "café=1")),
                EVENT,
                RUN,
                1,
                "INITIAL");

        assertThat(names(outgoing))
                .containsExactly(
                        "X-Kept",
                        "X-HookFerry-Event-Id",
                        "X-HookFerry-Run-Id",
                        "X-HookFerry-Attempt",
                        "X-HookFerry-Run-Kind");
    }

    @Test
    void replacesEverySpoofedHookFerryHeaderWithExactlyOneOwnValue() {
        List<Header> outgoing = OutgoingHeaders.forAttempt(
                List.of(
                        List.of("X-HookFerry-Event-Id", "spoofed"),
                        List.of("x-hookferry-run-id", "spoofed"),
                        List.of("X-HOOKFERRY-ATTEMPT", "99"),
                        List.of("X-HookFerry-Run-Kind", "REPLAY"),
                        List.of("X-HookFerry-Anything", "spoofed")),
                EVENT,
                RUN,
                1,
                "INITIAL");

        assertThat(outgoing)
                .containsExactly(
                        new Header("X-HookFerry-Event-Id", EVENT.toString()),
                        new Header("X-HookFerry-Run-Id", RUN.toString()),
                        new Header("X-HookFerry-Attempt", "1"),
                        new Header("X-HookFerry-Run-Kind", "INITIAL"));
    }

    @Test
    void keepsSpacesTabsAndEveryVisibleAsciiCharacterInAValue() {
        String value = "a b\tc !\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";

        List<Header> outgoing =
                OutgoingHeaders.forAttempt(List.of(List.of("X-Test-Only", value)), EVENT, RUN, 1, "INITIAL");

        assertThat(outgoing.getFirst()).isEqualTo(new Header("X-Test-Only", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {"café", "line\r\nX-Injected: 1", "nul\u0000", "del\u007f", "€"})
    void refusesAValueThatCannotBeSentUnchanged(String value) {
        assertThatThrownBy(() ->
                        OutgoingHeaders.forAttempt(List.of(List.of("X-Test-Only", value)), EVENT, RUN, 1, "INITIAL"))
                .isInstanceOf(UnsendableHeaderException.class)
                .hasMessageNotContaining(value);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "X Space", "X:Colon", "X-é", "X(Paren)"})
    void refusesANameThatIsNoToken(String name) {
        assertThatThrownBy(() ->
                        OutgoingHeaders.forAttempt(List.of(List.of(name, "test-only-value")), EVENT, RUN, 1, "INITIAL"))
                .isInstanceOf(UnsendableHeaderException.class);
    }

    @Test
    void ignoresAnUnsendableValueOfAHeaderThatIsRemovedAnyway() {
        List<Header> outgoing = OutgoingHeaders.forAttempt(
                List.of(List.of("traceparent", "café"), List.of("X-Kept", "yes")), EVENT, RUN, 1, "INITIAL");

        assertThat(names(outgoing)).startsWith("X-Kept");
    }

    @Test
    void namesAHeaderButNeverItsValue() {
        assertThat(new Header("Authorization", "Bearer test-only-secret").toString())
                .contains("Authorization")
                .doesNotContain("test-only-secret");
    }

    private static List<String> names(List<Header> headers) {
        return headers.stream().map(Header::name).toList();
    }
}
