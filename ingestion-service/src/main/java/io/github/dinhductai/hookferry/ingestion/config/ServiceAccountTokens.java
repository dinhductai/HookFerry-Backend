package io.github.dinhductai.hookferry.ingestion.config;

import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestClient;

/**
 * Puts the service account's token on every call to Management (M1-4), with Spring Security's OAuth2 client and no
 * Spring Boot configuration: the {@code client_credentials} grant, the secret sent as HTTP Basic, and the token cached
 * in memory until shortly before it expires (Spring's 60 seconds). A 401 or 403 from Management drops the cached
 * token, so the next call asks Keycloak for a new one.
 *
 * <p>Keycloak's token endpoint is called with the same request factory as Management, so with the same timeouts and
 * without following redirects. When Keycloak gives no token, the call to Management fails with an {@code
 * OAuth2AuthorizationException} and never reaches Management.
 */
final class ServiceAccountTokens {

    static final String REGISTRATION_ID = "keycloak";

    /** The same rule {@code install.sh} applies: at least 32 letters, digits, {@code -} or {@code _}. */
    private static final Pattern VALID_SECRET = Pattern.compile("[A-Za-z0-9_-]{32,}");

    private ServiceAccountTokens() {}

    /**
     * @throws IllegalStateException if the secret is malformed; the message names the variable, never the value
     */
    static ClientHttpRequestInterceptor interceptor(
            ServiceAccountProperties account, ClientHttpRequestFactory requestFactory) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(REGISTRATION_ID)
                .clientId(String.valueOf(account.clientId()))
                .clientSecret(requireValidSecret(account.clientSecret()))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(String.valueOf(account.tokenUri()))
                .build();
        InMemoryClientRegistrationRepository registrations = new InMemoryClientRegistrationRepository(registration);
        InMemoryOAuth2AuthorizedClientService tokens = new InMemoryOAuth2AuthorizedClientService(registrations);

        RestClientClientCredentialsTokenResponseClient tokenRequests =
                new RestClientClientCredentialsTokenResponseClient();
        tokenRequests.setRestClient(RestClient.builder()
                .requestFactory(requestFactory)
                .configureMessageConverters(converters -> converters
                        .addCustomConverter(new FormHttpMessageConverter())
                        .addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter()))
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build());

        AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
                new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, tokens);
        manager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder()
                .clientCredentials(credentials -> credentials.accessTokenResponseClient(tokenRequests))
                .build());

        // The service itself is the principal: one token for every call, whichever thread makes it.
        Authentication service = UsernamePasswordAuthenticationToken.unauthenticated(registration.getClientId(), null);
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(manager);
        interceptor.setClientRegistrationIdResolver(request -> REGISTRATION_ID);
        interceptor.setPrincipalResolver(request -> service);
        interceptor.setAuthorizationFailureHandler(
                OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(tokens));
        return interceptor;
    }

    private static String requireValidSecret(@Nullable String secret) {
        if (secret == null || !VALID_SECRET.matcher(secret).matches()) {
            throw new IllegalStateException("HOOKFERRY_INGESTION_CLIENT_SECRET must be at least 32 characters from"
                    + " A-Z, a-z, 0-9, - and _ (see README.md, \"Keycloak\")");
        }
        return secret;
    }
}
