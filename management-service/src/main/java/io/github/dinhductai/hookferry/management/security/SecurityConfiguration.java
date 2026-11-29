package io.github.dinhductai.hookferry.management.security;

import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;

/**
 * Stateless and deny-by-default: every path needs a rule below, and anything else is refused, with 401 without
 * credentials and 403 with them. Until M1-4 the only credential is the internal token.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    private static final String[] INTERNAL_API = {
        "/internal/v1/ingestion/endpoints",
        "/internal/v1/ingestion/endpoints/{endpointId}",
        "/internal/v1/delivery/endpoints",
        "/internal/v1/delivery/endpoints/{endpointId}"
    };

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http, InternalApiProperties internalApi, ProblemDetailsSecurityHandler problemDetails)
            throws Exception {
        http
                // No sessions, cookies, login pages or redirects: every request carries its credential.
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .addFilterBefore(
                        new InternalTokenAuthenticationFilter(internalApi.token()), AnonymousAuthenticationFilter.class)
                .exceptionHandling(exceptions ->
                        exceptions.authenticationEntryPoint(problemDetails).accessDeniedHandler(problemDetails))
                .authorizeHttpRequests(requests -> requests
                        // The container's forward to the error page, after a request was already handled or refused.
                        .dispatcherTypeMatchers(DispatcherType.ERROR)
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, INTERNAL_API)
                        .hasRole(InternalTokenAuthenticationFilter.ROLE)
                        .anyRequest()
                        .denyAll());
        return http.build();
    }
}
