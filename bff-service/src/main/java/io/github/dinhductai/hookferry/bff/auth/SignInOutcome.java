package io.github.dinhductai.hookferry.bff.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;

/**
 * Where the browser goes when Keycloak sends it back: to the {@code returnTo} path kept at the start, or to the Shell's
 * sign-in page with a fixed error code. Both are built from the configured dashboard address. Keycloak's own error text
 * is never shown or logged: only its OAuth 2.0 error code is.
 */
final class SignInOutcome implements AuthenticationSuccessHandler, AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(SignInOutcome.class);

    private final AuthProperties properties;

    SignInOutcome(AuthProperties properties) {
        this.properties = properties;
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request, HttpServletResponse response, Authentication authentication)
            throws IOException {
        HttpSession session = request.getSession(false);
        String returnTo = ReturnTo.HOME;
        if (session != null && session.getAttribute(ReturnTo.SESSION_ATTRIBUTE) instanceof String saved) {
            returnTo = ReturnTo.sanitize(saved);
            session.removeAttribute(ReturnTo.SESSION_ATTRIBUTE);
        }
        log.atInfo().log("Signed in");
        response.sendRedirect(properties.dashboard(returnTo));
    }

    @Override
    public void onAuthenticationFailure(
            HttpServletRequest request, HttpServletResponse response, AuthenticationException failure)
            throws IOException {
        String code = errorCode(failure);
        log.atWarn()
                .addKeyValue("reason", code)
                .addKeyValue("errorType", failure.getClass().getName())
                .log("Sign-in failed");
        response.sendRedirect(properties.dashboard("/login?error=" + code));
    }

    /**
     * A fixed code for the Shell: {@code provider-unavailable} when Keycloak's token endpoint could not be used,
     * {@code sign-in-failed} for anything else (a wrong state, a refused code, an invalid ID token).
     */
    static String errorCode(AuthenticationException failure) {
        return failure instanceof OAuth2AuthenticationException oauth
                        && "invalid_token_response".equals(oauth.getError().getErrorCode())
                ? "provider-unavailable"
                : "sign-in-failed";
    }
}
