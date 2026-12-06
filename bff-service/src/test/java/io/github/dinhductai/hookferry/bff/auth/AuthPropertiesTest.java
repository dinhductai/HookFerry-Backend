package io.github.dinhductai.hookferry.bff.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AuthPropertiesTest {

    private static final String SECRET = "test-only-client-secret";

    private static AuthProperties properties(String issuer, String secret, String dashboard, Duration absolute) {
        return new AuthProperties(
                URI.create(issuer), "hookferry-bff", secret, URI.create(dashboard), absolute, Duration.ofSeconds(5));
    }

    @Test
    void buildsEndpointsAndRedirectsWithoutDoubleSlashes() {
        AuthProperties properties = properties(
                "http://hookferry.localhost:8080/auth/realms/hookferry/",
                SECRET,
                "http://hookferry.localhost:8080/",
                Duration.ofHours(8));

        assertThat(properties.endpoint("token"))
                .hasToString("http://hookferry.localhost:8080/auth/realms/hookferry/protocol/openid-connect/token");
        assertThat(properties.dashboard("/api/auth/callback"))
                .isEqualTo("http://hookferry.localhost:8080/api/auth/callback");
    }

    @Test
    void neverShowsTheSecret() {
        AuthProperties properties =
                properties("http://kc.test/auth/realms/x", SECRET, "http://dash.test", Duration.ofHours(8));

        assertThat(properties.toString()).doesNotContain(SECRET);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void refusesAMissingSecretNamingTheVariableOnly(String secret) {
        assertThatIllegalStateException()
                .isThrownBy(() -> properties("http://kc.test/r", secret, "http://dash.test", Duration.ofHours(8)))
                .withMessageContaining("HOOKFERRY_BFF_CLIENT_SECRET");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://kc.test/r", "/auth/realms/x", "http://user@kc.test/r", "http://kc.test/r?x=y"})
    void refusesAnIssuerThatIsNotAPlainHttpUrl(String issuer) {
        assertThatIllegalStateException()
                .isThrownBy(() -> properties(issuer, SECRET, "http://dash.test", Duration.ofHours(8)))
                .withMessageContaining("HOOKFERRY_ISSUER_URI");
    }

    @Test
    void refusesANonPositiveAbsoluteTimeout() {
        assertThatIllegalStateException()
                .isThrownBy(() -> properties("http://kc.test/r", SECRET, "http://dash.test", Duration.ZERO))
                .withMessageContaining("HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT");
    }
}
