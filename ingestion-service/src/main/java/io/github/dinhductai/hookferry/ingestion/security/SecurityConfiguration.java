package io.github.dinhductai.hookferry.ingestion.security;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;

/**
 * The status API's security (M1-9): stateless, and only for {@code /api/ingestion/**}. There the only credential is
 * the operator's Keycloak access token, which the BFF relays, and it needs the realm role {@code hookferry-admin}.
 *
 * <p>Every other path, the webhook path and the health endpoints among them, is outside this chain and answers as
 * before: a webhook never needs a token, and Ingestion never contacts Keycloak for one.
 */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    /** The realm role the status API needs. */
    static final String ADMIN_ROLE = "hookferry-admin";

    @Bean
    JwtDecoder jwtDecoder(TokenProperties tokens) {
        return DashboardTokens.decoder(tokens);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ProblemDetailsSecurityHandler problemDetails)
            throws Exception {
        http.securityMatcher("/api/ingestion/**")
                // No sessions, cookies, login pages or redirects: every request carries its credential.
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                // A Bearer token in the Authorization header only, never in a query or form parameter. A token that
                // fails a check is answered like no token: 401, without saying which check failed.
                .oauth2ResourceServer(resourceServer -> resourceServer
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(DashboardTokens.authentication()))
                        .authenticationEntryPoint(problemDetails)
                        .accessDeniedHandler(problemDetails)
                        .withObjectPostProcessor(answerFailuresWith(problemDetails)))
                .exceptionHandling(exceptions ->
                        exceptions.authenticationEntryPoint(problemDetails).accessDeniedHandler(problemDetails))
                .authorizeHttpRequests(requests -> requests
                        // The container's forward to the error page, after a request was already handled or refused.
                        .dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()
                        .anyRequest()
                        .hasRole(ADMIN_ROLE));
        return http.build();
    }

    /**
     * Spring rethrows a failure to check a token at all (Keycloak's keys could not be fetched) instead of answering it,
     * and the container would log it and answer 500. Answered here instead, {@code ProblemDetailsAdvice} makes it a
     * 503, which the BFF passes on, never a 401, which would blame the operator's token.
     */
    private static ObjectPostProcessor<BearerTokenAuthenticationFilter> answerFailuresWith(
            ProblemDetailsSecurityHandler problemDetails) {
        return new ObjectPostProcessor<>() {
            @Override
            public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                AuthenticationEntryPointFailureHandler failures =
                        new AuthenticationEntryPointFailureHandler(problemDetails);
                failures.setRethrowAuthenticationServiceException(false);
                filter.setAuthenticationFailureHandler(failures);
                return filter;
            }
        };
    }
}
