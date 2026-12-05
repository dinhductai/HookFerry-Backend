package io.github.dinhductai.hookferry.bff.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReturnToTest {

    @ParameterizedTest
    @ValueSource(strings = {"/", "/deliveries", "/deliveries/0b6e6c1a?tab=attempts#top", "/apis", "/authors"})
    void keepsAPlainDashboardPath(String path) {
        assertThat(ReturnTo.sanitize(path)).isEqualTo(path);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "deliveries",
                "//evil.example",
                "/\\evil.example",
                "https://evil.example/",
                "/ops page",
                "/tab\there",
                "/caf\u00e9",
                "/api",
                "/api/auth/logout",
                "/API/session",
                "/auth",
                "/auth/realms/hookferry"
            })
    void sendsAnythingElseHome(String path) {
        assertThat(ReturnTo.sanitize(path)).isEqualTo(ReturnTo.HOME);
    }

    @Test
    void sendsNothingAndOverlongPathsHome() {
        assertThat(ReturnTo.sanitize(null)).isEqualTo(ReturnTo.HOME);
        assertThat(ReturnTo.sanitize("/" + "a".repeat(ReturnTo.MAX_LENGTH - 1))).hasSize(ReturnTo.MAX_LENGTH);
        assertThat(ReturnTo.sanitize("/" + "a".repeat(ReturnTo.MAX_LENGTH))).isEqualTo(ReturnTo.HOME);
    }
}
