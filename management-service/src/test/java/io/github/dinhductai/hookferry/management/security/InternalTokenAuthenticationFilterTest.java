package io.github.dinhductai.hookferry.management.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class InternalTokenAuthenticationFilterTest {

    private static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private final InternalTokenAuthenticationFilter filter = new InternalTokenAuthenticationFilter(TOKEN);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void requiresAToken(String token) {
        assertThatThrownBy(() -> new InternalTokenAuthenticationFilter(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("HOOKFERRY_INTERNAL_TOKEN is required: Ingestion and Delivery authenticate with it");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "changeme",
                "0123456789abcdef0123456789abcdef0123456789", // 42 characters
                "0123456789abcdef0123456789abcdef0123456789 secret",
                "0123456789abcdef0123456789abcdef0123456789:secret",
                "0123456789abcdef0123456789abcdef0123456789=secret"
            })
    void rejectsAMalformedTokenWithoutRepeatingIt(String token) {
        assertThatThrownBy(() -> new InternalTokenAuthenticationFilter(token))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("HOOKFERRY_INTERNAL_TOKEN must be at least 43 characters")
                .message()
                .doesNotContain(token);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "0123456789abcdef0123456789abcdef0123456789a", // 43 characters
                "AZaz09-._~+/AZaz09-._~+/AZaz09-._~+/AZaz09-._~+/==",
                TOKEN
            })
    void acceptsAnRfc6750TokenOfAtLeast43Characters(String token) {
        assertThat(new InternalTokenAuthenticationFilter(token)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", "bearer ", "BEARER "})
    void authenticatesTheInternalServiceWithTheToken(String scheme) throws Exception {
        Authentication authentication = authenticationFor(scheme + TOKEN);

        assertThat(authentication).isNotNull();
        assertThat(authentication.getAuthorities())
                .extracting(GrantedAuthority::getAuthority)
                .containsExactly("ROLE_INTERNAL_SERVICE");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(
            strings = {
                "",
                "Bearer",
                "Bearer ",
                "Bearer wrong",
                "Bearer " + TOKEN + "0",
                "Bearer " + "123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                "Bearer  " + TOKEN,
                "Basic " + TOKEN,
                TOKEN
            })
    void leavesEveryOtherRequestAnonymous(String authorization) throws Exception {
        assertThat(authenticationFor(authorization)).isNull();
    }

    @Test
    void continuesTheChainEitherWay() throws Exception {
        AtomicReference<Boolean> chainCalled = new AtomicReference<>(false);

        filter.doFilter(
                new MockHttpServletRequest(), new MockHttpServletResponse(), (req, res) -> chainCalled.set(true));

        assertThat(chainCalled).hasValue(true);
    }

    private Authentication authenticationFor(String authorization) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/v1/ingestion/endpoints");
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        AtomicReference<Authentication> seenByChain = new AtomicReference<>();

        filter.doFilter(
                request,
                new MockHttpServletResponse(),
                (req, res) -> seenByChain.set(SecurityContextHolder.getContext().getAuthentication()));

        return seenByChain.get();
    }
}
