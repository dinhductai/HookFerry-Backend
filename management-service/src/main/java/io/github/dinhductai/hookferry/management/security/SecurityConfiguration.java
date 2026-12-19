package io.github.dinhductai.hookferry.management.security;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;

/**
 * Stateless and deny-by-default: every path needs a rule below, and anything else is refused, with 401 without
 * credentials and 403 with them. Two Keycloak tokens are accepted ({@link TokenAuthorities}): a service account's
 * (Ingestion's and Delivery's, M1-4), with the scope {@code config.read}, for the internal API; and the operator's,
 * relayed by the BFF, with the realm role {@code hookferry-admin}, for the admin API and its OpenAPI description
 * (M1-5).
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    private static final String[] INTERNAL_API = {
        "/internal/v1/ingestion/endpoints",
        "/internal/v1/ingestion/endpoints/{endpointId}",
        "/internal/v1/delivery/endpoints",
        "/internal/v1/delivery/endpoints/{endpointId}"
    };

    /** The authority Spring Security makes of the token's scope {@code config.read}. */
    static final String CONFIG_READ = "SCOPE_config.read";

    /** The realm role every dashboard API needs. */
    static final String ADMIN_ROLE = "hookferry-admin";

    /** The admin API, which the BFF relays under the same path, and its OpenAPI description. */
    private static final String[] ADMIN_API = {
        "/api/management/**", "/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/**"
    };

    @Bean
    JwtDecoder jwtDecoder(TokenProperties tokens) {
        return ServiceTokens.decoder(tokens);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ProblemDetailsSecurityHandler problemDetails)
            throws Exception {
        http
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
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(TokenAuthorities.authentication()))
                        .authenticationEntryPoint(problemDetails)
                        .accessDeniedHandler(problemDetails)
                        .withObjectPostProcessor(answerFailuresWith(problemDetails)))
                .exceptionHandling(exceptions ->
                        exceptions.authenticationEntryPoint(problemDetails).accessDeniedHandler(problemDetails))
                .authorizeHttpRequests(requests -> requests
                        // The container's forward to the error page, after a request was already handled or refused.
                        .dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers(
                                HttpMethod.GET, "/actuator/health", "/actuator/health/**", "/actuator/prometheus")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, INTERNAL_API)
                        .hasAuthority(CONFIG_READ)
                        .requestMatchers(ADMIN_API)
                        .hasRole(ADMIN_ROLE)
                        .anyRequest()
                        .denyAll());
        return http.build();
    }

    /**
     * Spring rethrows a failure to check a token at all (Keycloak's keys could not be fetched) instead of answering it,
     * and the container would log it and answer 500. Answered here instead, {@code ProblemDetailsAdvice} makes it a
     * 503, which the caller retries, never a 401, which would blame its token.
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
