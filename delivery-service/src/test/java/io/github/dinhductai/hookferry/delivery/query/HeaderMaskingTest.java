package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class HeaderMaskingTest {

    @ParameterizedTest
    @CsvSource(
            delimiterString = " -> ",
            value = {
                "Bearer test-only-secret -> Bearer ***",
                "bearer test-only-secret -> bearer ***",
                "Basic dGVzdDpvbmx5 -> Basic ***",
                "Digest username=\"test-only\", response=\"abc\" -> Digest ***",
                "Negotiate YIIB test-only -> Negotiate ***",
                "Bearer\ttest-only-secret -> Bearer ***",
                // Any other scheme, or no credentials after a known one, is masked whole.
                "token test-only-secret -> ***",
                "AWS4-HMAC-SHA256 Credential=test-only -> ***",
                "test-only-secret -> ***",
                "Bearer -> ***",
                "'Bearer   ' -> ***",
                "' Bearer test-only' -> ***"
            })
    void keepsOnlyARecognisedAuthorizationScheme(String value, String masked) {
        assertThat(HeaderMasking.maskValue("Authorization", value)).isEqualTo(masked);
        assertThat(HeaderMasking.maskValue("proxy-authorization", value)).isEqualTo(masked);
        assertThat(HeaderMasking.maskValue("AUTHORIZATION", value)).isEqualTo(masked);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Cookie",
                "set-cookie",
                "COOKIE2",
                "Set-Cookie2",
                "Location",
                "content-location",
                "Referer",
                "Link",
                "Refresh",
                // Sensitive keywords, ignoring case, '-', '_' and '.'
                "X-Api-Key",
                "x_api_key",
                "X-APIKEY",
                "Api.Key",
                "X-Auth-Token",
                "X-Hub-Signature-256",
                "X-Webhook-Secret",
                "X-Session-Id",
                "x-password",
                "X-Authentication",
                "WWW-Authenticate",
                "OAuth-Thing"
            })
    void masksTheWholeValueOfCookieUrlAndSensitiveHeaders(String name) {
        assertThat(HeaderMasking.maskValue(name, "https://user:test-only@example.test/p?token=x"))
                .as(name)
                .isEqualTo("***");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Content-Type", "User-Agent", "X-GitHub-Event", "X-Request-Id", "Accept", "X-Key"})
    void keepsOtherValuesExactly(String name) {
        assertThat(HeaderMasking.maskValue(name, "test-only value, with; anything=1"))
                .isEqualTo("test-only value, with; anything=1");
    }

    @Test
    void keepsAnEmptyValueEmpty() {
        assertThat(HeaderMasking.maskValue("Authorization", "")).isEmpty();
        assertThat(HeaderMasking.maskValue("Cookie", "")).isEmpty();
        assertThat(HeaderMasking.maskValue("X-Api-Key", "")).isEmpty();
    }

    @Test
    void keepsEveryLineInOrderWithDuplicatesAndTheNamesAsReceived() {
        List<HeaderLine> masked = HeaderMasking.mask(
                List.of(
                        List.of("X-Test-Only", "first"),
                        List.of("set-cookie", "a=test-only"),
                        List.of("Authorization", "Bearer test-only-secret"),
                        List.of("set-cookie", "b=test-only"),
                        List.of("X-Test-Only", "second")),
                Set.of());

        assertThat(masked)
                .containsExactly(
                        new HeaderLine("X-Test-Only", "first"),
                        new HeaderLine("set-cookie", "***"),
                        new HeaderLine("Authorization", "Bearer ***"),
                        new HeaderLine("set-cookie", "***"),
                        new HeaderLine("X-Test-Only", "second"));
    }

    @Test
    void neverChangesTheStoredLines() {
        List<String> stored = List.of("Authorization", "Bearer test-only-secret");

        HeaderMasking.mask(List.of(stored), Set.of());

        assertThat(stored).containsExactly("Authorization", "Bearer test-only-secret");
    }

    @Test
    void namesAHeaderLineButNeverItsValue() {
        assertThat(new HeaderLine("X-Test-Only", "test-only-value").toString())
                .contains("X-Test-Only")
                .doesNotContain("test-only-value");
    }

    @Test
    void masksAHeaderTheAdministratorListedWhateverItsCase() {
        Set<String> listed = Set.of("x-shop-id");

        assertThat(HeaderMasking.maskValue("X-Shop-Id", "test-only-shop", listed))
                .isEqualTo("***");
        assertThat(HeaderMasking.maskValue("X-SHOP-ID", "test-only-shop", listed))
                .isEqualTo("***");
        assertThat(HeaderMasking.maskValue("X-Shop-Ids", "kept", listed)).isEqualTo("kept");
        assertThat(HeaderMasking.maskValue("X-Shop-Id", "", listed)).isEmpty();
        assertThat(HeaderMasking.maskValue("X-Shop-Id", "kept"))
                .as("not listed")
                .isEqualTo("kept");
    }

    @Test
    void unmasksNothingButCopiesTheLinesInOrderForTheReveal() {
        assertThat(HeaderMasking.unmasked(List.of(List.of("Authorization", "Bearer test-only"), List.of("A", ""))))
                .containsExactly(new HeaderLine("Authorization", "Bearer test-only"), new HeaderLine("A", ""));
    }
}
