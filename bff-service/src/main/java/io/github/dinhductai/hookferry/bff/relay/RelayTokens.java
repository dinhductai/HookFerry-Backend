package io.github.dinhductai.hookferry.bff.relay;

import io.github.dinhductai.hookferry.bff.auth.AuthProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.http.HttpClient;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.ClientAuthorizationException;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * The operator's access token for a relayed request (M1-4): the one in the session, refreshed with the session's
 * refresh token when it expires within 60 seconds (Spring's clock skew), and the refreshed tokens saved back to the
 * session, so to Redis. The token never leaves the BFF but towards Delivery and, since M1-5, Management.
 *
 * <ul>
 *   <li>Keycloak refuses the refresh ({@code invalid_grant}: its session ended or expired): the BFF's session ends too,
 *       and the request gets 401, so the Shell shows its sign-in page ({@link SessionEndedException}).
 *   <li>Keycloak cannot be reached, or answers with anything else: the session is kept, and the request gets 503
 *       {@code provider-unavailable} ({@link ProviderUnavailableException}); a later request refreshes again.
 * </ul>
 *
 * <p>Keycloak's token endpoint is called with a 2-second connect and a 5-second read timeout, without following
 * redirects. Logs name the OAuth error code at most, never a token.
 */
@Component
public class RelayTokens {

    private static final Logger log = LoggerFactory.getLogger(RelayTokens.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REFRESH_BEFORE_EXPIRY = Duration.ofSeconds(60);

    private final OAuth2AuthorizedClientRepository authorizedClients;
    private final DefaultOAuth2AuthorizedClientManager manager;

    RelayTokens(ClientRegistrationRepository registrations, OAuth2AuthorizedClientRepository authorizedClients) {
        this.authorizedClients = authorizedClients;
        this.manager = new DefaultOAuth2AuthorizedClientManager(registrations, authorizedClients);
        manager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder()
                .authorizationCode()
                .refreshToken(refresh ->
                        refresh.clockSkew(REFRESH_BEFORE_EXPIRY).accessTokenResponseClient(refreshRequests()))
                .build());
    }

    /**
     * The access token to relay, refreshed first if it is about to expire.
     *
     * @throws SessionEndedException if the session holds no tokens or Keycloak refused the refresh; the session is
     *     invalidated
     * @throws ProviderUnavailableException if Keycloak could not refresh the token; the session is kept
     */
    public RelayToken accessToken(HttpServletRequest request, HttpServletResponse response) {
        Authentication user = SecurityContextHolder.getContext().getAuthentication();
        if (user == null) {
            throw endSession(request, "no-session");
        }
        OAuth2AuthorizedClient before =
                authorizedClients.loadAuthorizedClient(AuthProperties.REGISTRATION_ID, user, request);
        OAuth2AuthorizedClient after;
        try {
            after = manager.authorize(OAuth2AuthorizeRequest.withClientRegistrationId(AuthProperties.REGISTRATION_ID)
                    .principal(user)
                    .attribute(HttpServletRequest.class.getName(), request)
                    .attribute(HttpServletResponse.class.getName(), response)
                    .build());
        } catch (ClientAuthorizationException failure) {
            String code = failure.getError().getErrorCode();
            if (OAuth2ErrorCodes.INVALID_GRANT.equals(code) || before == null) {
                throw endSession(request, code);
            }
            log.atWarn().addKeyValue("oauthError", safeCode(code)).log("Token refresh failed; the session is kept");
            throw new ProviderUnavailableException();
        }
        if (after == null) {
            throw endSession(request, "no-tokens");
        }
        OAuth2AccessToken token = after.getAccessToken();
        boolean refreshed =
                before == null || !before.getAccessToken().getTokenValue().equals(token.getTokenValue());
        return new RelayToken(token.getTokenValue(), refreshed);
    }

    private static SessionEndedException endSession(HttpServletRequest request, @Nullable String reason) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        log.atInfo().addKeyValue("reason", safeCode(reason)).log("Session ended: its tokens cannot be refreshed");
        return new SessionEndedException();
    }

    /** OAuth error codes are lower-case ASCII words; anything else from Keycloak's answer is not logged. */
    private static String safeCode(@Nullable String code) {
        return code != null && code.matches("[a-z_-]{1,64}") ? code : "unknown";
    }

    private static RestClientRefreshTokenTokenResponseClient refreshRequests() {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(READ_TIMEOUT);
        RestClientRefreshTokenTokenResponseClient refreshRequests = new RestClientRefreshTokenTokenResponseClient();
        refreshRequests.setRestClient(RestClient.builder()
                .requestFactory(requests)
                .configureMessageConverters(converters -> converters
                        .addCustomConverter(new FormHttpMessageConverter())
                        .addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build());
        return refreshRequests;
    }

    /**
     * @param value the access token, for the relayed service's {@code Authorization} header only
     * @param refreshed whether it was refreshed for this request, for the relay's log line
     */
    public record RelayToken(String value, boolean refreshed) {
        @Override
        public String toString() {
            return "RelayToken[refreshed=" + refreshed + "]";
        }
    }
}
