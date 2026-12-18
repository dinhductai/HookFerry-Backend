package io.github.dinhductai.hookferry.ingestion.security;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.client.RestTemplate;

/**
 * The checks on a dashboard token, the operator's access token the BFF relays (M1-4): Keycloak's signature (RS256,
 * from the realm's keys), its issuer, the audience {@code hookferry-ingestion}, and its expiry and not-before, with 30
 * seconds of clock skew. Its realm roles become authorities named {@code ROLE_<role>}.
 */
final class DashboardTokens {

    /** Ingestion's client ID, which the BFF's audience mapper adds to the token's {@code aud}. */
    static final String AUDIENCE = "hookferry-ingestion";

    static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    /** The keys are fetched while a request waits, so Keycloak's answer is bounded. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private static final String ROLE_PREFIX = "ROLE_";

    private DashboardTokens() {}

    /**
     * Fetches the keys lazily, at the first token rather than at startup, and caches them; an unknown key ID fetches
     * them again, so Keycloak's key rotation needs no restart.
     */
    static JwtDecoder decoder(TokenProperties tokens) {
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(READ_TIMEOUT);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(tokens.jwkSetUrl())
                .restOperations(new RestTemplate(requests))
                .build();
        decoder.setJwtValidator(validator(tokens.issuer()));
        return decoder;
    }

    /** Spring's defaults (the token type among them), with this service's issuer, audience and clock skew. */
    static OAuth2TokenValidator<Jwt> validator(String issuer) {
        return JwtValidators.createDefaultWithValidators(
                new JwtTimestampValidator(CLOCK_SKEW),
                new JwtIssuerValidator(issuer),
                new JwtAudienceValidator(AUDIENCE));
    }

    /**
     * The token's realm roles, from Keycloak's {@code realm_access.roles}, as {@code ROLE_<role>}. The token's scopes
     * give no authority: a service account's {@code config.read} opens nothing here.
     */
    static Converter<Jwt, AbstractAuthenticationToken> authentication() {
        return jwt -> new JwtAuthenticationToken(jwt, realmRoles(jwt), jwt.getSubject());
    }

    static List<GrantedAuthority> realmRoles(Jwt jwt) {
        if (jwt.getClaims().get("realm_access") instanceof Map<?, ?> access
                && access.get("roles") instanceof Collection<?> roles) {
            return roles.stream()
                    .filter(String.class::isInstance)
                    .map(role -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + role))
                    .toList();
        }
        return List.of();
    }
}
