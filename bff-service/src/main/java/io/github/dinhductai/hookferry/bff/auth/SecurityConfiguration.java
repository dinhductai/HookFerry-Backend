package io.github.dinhductai.hookferry.bff.auth;

import io.github.dinhductai.hookferry.bff.error.ProblemWriter;
import io.github.dinhductai.hookferry.bff.session.AbsoluteTimeoutFilter;
import io.github.dinhductai.hookferry.bff.session.SessionStoreFailureFilter;
import java.time.Clock;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.savedrequest.NullRequestCache;
import org.springframework.session.web.http.SessionRepositoryFilter;

/**
 * The BFF's security (M1-3, ADR 0009): sign-in through Keycloak with the authorization code flow and PKCE, a
 * server-side session in Redis, CSRF protection for every request that changes state, and sign-out that ends the
 * Keycloak session too.
 *
 * <p>Deny by default: every path but the session view, the health endpoints and the error page needs a session, and an
 * unauthenticated request gets a 401 Problem Details, never a redirect. Since M1-4 the Delivery routes also need the
 * realm role {@code hookferry-admin}, from the ID token's roles: without it the answer is 403, and Delivery is never
 * called. Delivery checks the role again, in the access token the BFF relays.
 *
 * <p>The BFF's own paths are all under {@code /api/}, the only prefix the edge sends to it:
 * {@code GET /api/auth/login}, {@code GET /api/auth/callback}, {@code GET /api/session} and
 * {@code POST /api/auth/logout}.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    static final String CALLBACK_PATH = "/api/auth/callback";
    static final String LOGOUT_PATH = "/api/auth/logout";

    /** The realm role the dashboard's data needs (M1-4). */
    static final String ADMIN_ROLE = "hookferry-admin";

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientRepository authorizedClients,
            AuthProperties properties) {
        SignInOutcome outcome = new SignInOutcome(properties);
        KeycloakSignOut signOut = new KeycloakSignOut(properties, authorizedClients);
        http.authorizeHttpRequests(requests -> requests.requestMatchers(HttpMethod.GET, "/api/session")
                        .permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus", "/error")
                        .permitAll()
                        .requestMatchers("/api/delivery/**", "/api/ingestion/**", "/api/management/**")
                        .access(SecurityConfiguration::requireAdminRole)
                        .anyRequest()
                        .authenticated())
                .oauth2Login(login -> login.loginPage(LoginRequestResolver.LOGIN_PATH)
                        .authorizationEndpoint(endpoint ->
                                endpoint.authorizationRequestResolver(new LoginRequestResolver(registrations)))
                        .redirectionEndpoint(endpoint -> endpoint.baseUri(CALLBACK_PATH))
                        .authorizedClientRepository(authorizedClients)
                        .successHandler(outcome)
                        .failureHandler(outcome))
                .logout(logout -> logout.logoutUrl(LOGOUT_PATH)
                        .addLogoutHandler(signOut)
                        .logoutSuccessHandler(signOut)
                        .deleteCookies("HOOKFERRY_SESSION"))
                .csrf(csrf -> csrf.spa())
                // A refused request is never stored in the session for later: that would write a session per request.
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .exceptionHandling(handling -> handling.authenticationEntryPoint(
                                (request, response, failure) -> ProblemWriter.write(
                                        request,
                                        response,
                                        HttpStatus.UNAUTHORIZED,
                                        "unauthenticated",
                                        "Sign in to use the dashboard."))
                        .accessDeniedHandler((request, response, denied) -> {
                            if (denied instanceof CsrfException) {
                                ProblemWriter.write(
                                        request,
                                        response,
                                        HttpStatus.FORBIDDEN,
                                        "csrf-token-invalid",
                                        "The request needs the X-XSRF-TOKEN header from the XSRF-TOKEN cookie.");
                            } else {
                                ProblemWriter.write(
                                        request, response, HttpStatus.FORBIDDEN, "forbidden", "This is not allowed.");
                            }
                        }));
        return http.build();
    }

    /**
     * The operator's realm roles, as {@code /api/session} shows them, must include {@code hookferry-admin}. Anyone not
     * signed in is refused too, and then gets the 401 of the entry point.
     */
    private static AuthorizationResult requireAdminRole(
            Supplier<? extends @Nullable Authentication> authentication, RequestAuthorizationContext request) {
        return new AuthorizationDecision(authentication.get() instanceof OAuth2AuthenticationToken signedIn
                && signedIn.getPrincipal() instanceof OidcUser user
                && SessionController.realmRoles(user).contains(ADMIN_ROLE));
    }

    /**
     * Keycloak's endpoints, built from the issuer: no discovery request at start, so the BFF starts while Keycloak is
     * down (logins then fail until it is back). The callback is built from the dashboard's address, never from the
     * request's {@code Host}.
     */
    @Bean
    ClientRegistrationRepository clientRegistrations(AuthProperties properties) {
        ClientRegistration keycloak = ClientRegistration.withRegistrationId(AuthProperties.REGISTRATION_ID)
                .clientId(properties.clientId())
                .clientSecret(properties.clientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri(properties.dashboard(CALLBACK_PATH))
                .scope("openid", "profile")
                .authorizationUri(properties.endpoint("auth").toString())
                .tokenUri(properties.endpoint("token").toString())
                .jwkSetUri(properties.endpoint("certs").toString())
                .issuerUri(properties.issuer().toString())
                .userNameAttributeName("preferred_username")
                .clientName("Keycloak")
                .build();
        return new InMemoryClientRegistrationRepository(keycloak);
    }

    /** The access and refresh tokens live in the session, so in Redis, never in the browser. */
    @Bean
    OAuth2AuthorizedClientRepository authorizedClientRepository() {
        return new HttpSessionOAuth2AuthorizedClientRepository();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Before Spring Session's filter, so it also sees a failure to read or write the session. */
    @Bean
    FilterRegistrationBean<SessionStoreFailureFilter> sessionStoreFailureFilter(AuthProperties properties) {
        FilterRegistrationBean<SessionStoreFailureFilter> registration =
                new FilterRegistrationBean<>(new SessionStoreFailureFilter(properties::dashboard));
        registration.setOrder(SessionRepositoryFilter.DEFAULT_ORDER - 1);
        return registration;
    }

    /** After Spring Session's filter, before Spring Security's. */
    @Bean
    FilterRegistrationBean<AbsoluteTimeoutFilter> absoluteTimeoutFilter(AuthProperties properties, Clock clock) {
        FilterRegistrationBean<AbsoluteTimeoutFilter> registration =
                new FilterRegistrationBean<>(new AbsoluteTimeoutFilter(properties.absoluteTimeout(), clock));
        registration.setOrder(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1);
        return registration;
    }
}
