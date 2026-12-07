package io.github.dinhductai.hookferry.ingestion.config;

import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Ingestion's Keycloak service account (M1-4), whose token Management's internal API requires. {@link
 * ServiceAccountTokens} checks the secret itself rather than through Bean Validation, whose startup error would print
 * the rejected value.
 *
 * @param clientId the confidential client in the realm, {@code hookferry-ingestion}
 * @param clientSecret its secret, from {@code HOOKFERRY_INGESTION_CLIENT_SECRET}; {@code install.sh} sets the same
 *     value on the client
 * @param tokenUri Keycloak's token endpoint on the Compose network, from {@code HOOKFERRY_TOKEN_URI}
 */
@ConfigurationProperties("hookferry.service-account")
public record ServiceAccountProperties(
        @Nullable String clientId,
        @Nullable String clientSecret,
        @Nullable URI tokenUri) {

    private static final Set<String> SCHEMES = Set.of("http", "https");

    public ServiceAccountProperties {
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalStateException("hookferry.service-account.client-id must be set");
        }
        if (tokenUri == null
                || tokenUri.getScheme() == null
                || !SCHEMES.contains(tokenUri.getScheme().toLowerCase(Locale.ROOT))
                || tokenUri.getHost() == null) {
            throw new IllegalStateException(
                    "hookferry.service-account.token-uri (HOOKFERRY_TOKEN_URI) must be an absolute http or https URL");
        }
    }

    @Override
    public String toString() {
        return "ServiceAccountProperties[clientId=" + clientId + ", clientSecret=***, tokenUri=" + tokenUri + "]";
    }
}
