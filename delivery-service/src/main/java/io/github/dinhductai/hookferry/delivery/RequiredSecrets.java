package io.github.dinhductai.hookferry.delivery;

import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Stops the start when a required secret is missing, before any bean is created and so before any connection is
 * attempted. Without it, a missing database password would surface only at the first connection, as a misleading
 * authentication error. {@code application.yaml} gives each of these an empty default, so that a missing variable
 * reaches this check as an empty value rather than as an unresolved placeholder.
 *
 * <p>The message names the variables, never a value. Their format is checked where they are used.
 */
@Configuration(proxyBeanMethods = false)
class RequiredSecrets {

    /** Each required property, and the environment variable that sets it. */
    private static final List<Map.Entry<String, String>> REQUIRED = List.of(
            Map.entry("spring.datasource.password", "DELIVERY_DB_PASSWORD"),
            Map.entry("hookferry.service-account.client-secret", "HOOKFERRY_DELIVERY_CLIENT_SECRET"),
            // The consumer's broker login, as in Ingestion. The user and virtual host are no secrets, but Spring's
            // defaults (guest, "/") would let the service start and never receive an event.
            Map.entry("spring.rabbitmq.username", "RABBITMQ_DEFAULT_USER"),
            Map.entry("spring.rabbitmq.password", "RABBITMQ_DEFAULT_PASS"),
            Map.entry("spring.rabbitmq.virtual-host", "RABBITMQ_DEFAULT_VHOST"),
            // Encrypts the destinations Delivery stores (M1-8); its format is checked in SecretsConfiguration.
            Map.entry("hookferry.secrets.installation-key", "HOOKFERRY_INSTALLATION_KEY"));

    @Bean
    static BeanFactoryPostProcessor requiredSecretsCheck(Environment environment) {
        return beanFactory -> check(environment);
    }

    static void check(Environment environment) {
        List<String> missing = REQUIRED.stream()
                .filter(required ->
                        environment.getProperty(required.getKey(), "").isBlank())
                .map(Map.Entry::getValue)
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("Required secrets are missing: " + String.join(", ", missing)
                    + ". Set them in deploy/.env (see README.md) or as environment variables.");
        }
    }
}
