package io.github.dinhductai.hookferry.bff.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

class SignInOutcomeTest {

    @Test
    void namesAnUnusableTokenEndpointProviderUnavailable() {
        assertThat(SignInOutcome.errorCode(
                        new OAuth2AuthenticationException(new OAuth2Error("invalid_token_response"))))
                .isEqualTo("provider-unavailable");
    }

    @Test
    void namesEveryOtherFailureSignInFailed() {
        assertThat(SignInOutcome.errorCode(
                        new OAuth2AuthenticationException(new OAuth2Error("invalid_state_parameter"))))
                .isEqualTo("sign-in-failed");
        assertThat(SignInOutcome.errorCode(new OAuth2AuthenticationException(new OAuth2Error("invalid_id_token"))))
                .isEqualTo("sign-in-failed");
        assertThat(SignInOutcome.errorCode(new BadCredentialsException("test-only")))
                .isEqualTo("sign-in-failed");
    }
}
