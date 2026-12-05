package io.github.dinhductai.hookferry.bff.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.web.authentication.logout.LogoutHandler;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Sign-out ends the Keycloak session too, server to server: the BFF posts the session's refresh token to Keycloak's
 * logout endpoint, with the client's credentials in the form. The browser never gets an ID token to send as
 * {@code id_token_hint}, so no token ever appears in a URL.
 *
 * <p>When Keycloak cannot be reached, the BFF's own session still ends; the answer says the Keycloak session may
 * remain, and the failure is logged without its message.
 */
final class KeycloakSignOut implements LogoutHandler, LogoutSuccessHandler {

    static final String PROVIDER_SIGNED_OUT = KeycloakSignOut.class.getName() + ".providerSignedOut";

    private static final Logger log = LoggerFactory.getLogger(KeycloakSignOut.class);

    private final AuthProperties properties;
    private final OAuth2AuthorizedClientRepository authorizedClients;
    private final RestClient keycloak;

    KeycloakSignOut(AuthProperties properties, OAuth2AuthorizedClientRepository authorizedClients) {
        this.properties = properties;
        this.authorizedClients = authorizedClients;
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(properties.logoutTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build());
        requests.setReadTimeout(properties.logoutTimeout());
        this.keycloak = RestClient.builder().requestFactory(requests).build();
    }

    /** Runs before the session is invalidated, while the authorized client is still in it. */
    @Override
    public void logout(
            HttpServletRequest request, HttpServletResponse response, @Nullable Authentication authentication) {
        request.setAttribute(PROVIDER_SIGNED_OUT, endKeycloakSession(request, authentication));
    }

    private boolean endKeycloakSession(HttpServletRequest request, @Nullable Authentication authentication) {
        OAuth2AuthorizedClient client = authentication == null
                ? null
                : authorizedClients.loadAuthorizedClient(AuthProperties.REGISTRATION_ID, authentication, request);
        OAuth2RefreshToken refreshToken = client == null ? null : client.getRefreshToken();
        if (refreshToken == null) {
            return false;
        }
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("refresh_token", refreshToken.getTokenValue());
        // In the form (client_secret_post), which needs no encoding rules beyond the form's own.
        form.add("client_id", properties.clientId());
        form.add("client_secret", properties.clientSecret());
        try {
            // Keycloak answers 204; a redirect, never followed, would mean the session was not ended.
            return keycloak.post()
                    .uri(properties.endpoint("logout"))
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .toBodilessEntity()
                    .getStatusCode()
                    .is2xxSuccessful();
        } catch (RestClientException failure) {
            log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("Keycloak sign-out failed");
            return false;
        }
    }

    /** 200 with {@code {"providerSignedOut": true|false}}: the Shell then shows its sign-in page. */
    @Override
    public void onLogoutSuccess(
            HttpServletRequest request, HttpServletResponse response, @Nullable Authentication authentication)
            throws IOException {
        boolean providerSignedOut = Boolean.TRUE.equals(request.getAttribute(PROVIDER_SIGNED_OUT));
        log.atInfo().addKeyValue("providerSignedOut", providerSignedOut).log("Signed out");
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getOutputStream()
                .write(("{\"providerSignedOut\":" + providerSignedOut + "}").getBytes(StandardCharsets.UTF_8));
    }
}
