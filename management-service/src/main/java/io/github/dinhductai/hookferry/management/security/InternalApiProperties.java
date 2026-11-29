package io.github.dinhductai.hookferry.management.security;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The internal API's shared token, from {@code HOOKFERRY_INTERNAL_TOKEN}. {@link InternalTokenAuthenticationFilter}
 * checks it itself rather than through Bean Validation, whose startup error would print the rejected value.
 *
 * @param token the token that Ingestion and Delivery send as {@code Authorization: Bearer <token>}
 */
@ConfigurationProperties("hookferry.internal-api")
public record InternalApiProperties(@Nullable String token) {

    @Override
    public String toString() {
        return "InternalApiProperties[token=***]";
    }
}
