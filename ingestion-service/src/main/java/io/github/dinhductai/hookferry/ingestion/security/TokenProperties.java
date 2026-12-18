package io.github.dinhductai.hookferry.ingestion.security;

import java.net.URI;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where the dashboard's tokens come from (M1-4): Keycloak's realm, through the BFF.
 *
 * @param issuerUri the realm's public issuer, {@code HOOKFERRY_ISSUER_URI}: every token's {@code iss} must equal it.
 *     It is compared, never fetched, so the service starts while Keycloak is down.
 * @param jwkSetUri the realm's signing keys, {@code HOOKFERRY_JWK_SET_URI}: Keycloak's address on the Compose network,
 *     fetched at the first token and cached
 */
@ConfigurationProperties("hookferry.tokens")
public record TokenProperties(
        @Nullable URI issuerUri, @Nullable URI jwkSetUri) {

    public TokenProperties {
        requireHttpUri(issuerUri, "HOOKFERRY_ISSUER_URI");
        requireHttpUri(jwkSetUri, "HOOKFERRY_JWK_SET_URI");
    }

    private static void requireHttpUri(@Nullable URI uri, String variable) {
        if (uri == null
                || uri.getHost() == null
                || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
            throw new IllegalStateException(variable + " must be an absolute http or https URL.");
        }
    }

    /** The issuer as tokens carry it in {@code iss}. */
    public String issuer() {
        return String.valueOf(issuerUri);
    }

    /** The signing keys' URL. */
    public String jwkSetUrl() {
        return String.valueOf(jwkSetUri);
    }
}
