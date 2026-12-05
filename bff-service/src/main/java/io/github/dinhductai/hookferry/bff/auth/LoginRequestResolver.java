package io.github.dinhductai.hookferry.bff.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

/**
 * Starts the sign-in on {@code GET /api/auth/login}: keeps the Shell's {@code returnTo} in the session, then redirects
 * to Keycloak with a state, a nonce and a PKCE {@code S256} challenge. A confidential client gets no PKCE from Spring
 * Security unless asked for it.
 */
final class LoginRequestResolver implements OAuth2AuthorizationRequestResolver {

    static final String LOGIN_PATH = "/api/auth/login";

    private final DefaultOAuth2AuthorizationRequestResolver delegate;

    LoginRequestResolver(ClientRegistrationRepository registrations) {
        // The base path is never matched: resolve(request) below decides which requests start a sign-in.
        delegate = new DefaultOAuth2AuthorizationRequestResolver(registrations, "/api/auth/login-unused");
        delegate.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
    }

    @Override
    public @Nullable OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod()) || !LOGIN_PATH.equals(request.getServletPath())) {
            return null;
        }
        OAuth2AuthorizationRequest authorization = delegate.resolve(request, AuthProperties.REGISTRATION_ID);
        if (authorization != null) {
            request.getSession()
                    .setAttribute(ReturnTo.SESSION_ATTRIBUTE, ReturnTo.sanitize(request.getParameter("returnTo")));
        }
        return authorization;
    }

    @Override
    public @Nullable OAuth2AuthorizationRequest resolve(HttpServletRequest request, String clientRegistrationId) {
        return null;
    }
}
