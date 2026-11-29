package io.github.dinhductai.hookferry.ingestion.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The internal API's shared token, from {@code HOOKFERRY_INTERNAL_TOKEN}. {@link ManagementConfigClient} checks it
 * itself rather than through Bean Validation, whose startup error would print the rejected value.
 *
 * @param token sent to Management as {@code Authorization: Bearer <token>}
 */
@ConfigurationProperties("hookferry.internal-api")
public record InternalApiProperties(@Nullable String token) {

    @Override
    public String toString() {
        return "InternalApiProperties[token=***]";
    }
}
