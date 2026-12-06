package io.github.dinhductai.hookferry.management.security;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtAudienceValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestTemplate;

/**
 * The checks on a service-account token (M1-4): Keycloak's signature (RS256, from the realm's keys), its issuer, the
 * audience {@code hookferry-management}, and its expiry and not-before, with 30 seconds of clock skew.
 */
final class ServiceTokens {

    /** Management's client ID, which the scope {@code config.read} adds to the token's {@code aud}. */
    static final String AUDIENCE = "hookferry-management";

    static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    /** The keys are fetched while a request waits, so Keycloak's answer is bounded. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private ServiceTokens() {}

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
        RestTemplate keys = new RestTemplate(requests);
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(tokens.jwkSetUrl())
                .restOperations(keys)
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
}
