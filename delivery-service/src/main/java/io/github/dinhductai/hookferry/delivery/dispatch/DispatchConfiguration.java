package io.github.dinhductai.hookferry.delivery.dispatch;

import java.util.concurrent.ThreadLocalRandom;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The dispatcher's HTTP client with its SSRF guard, its destination check and its retry policy, built once from {@link DispatcherProperties}. */
@Configuration(proxyBeanMethods = false)
class DispatchConfiguration {

    /** Closed with the application context, after the dispatcher has stopped. */
    @Bean
    WebhookSender webhookSender(DispatcherProperties properties) {
        return new WebhookSender(
                properties.connectTimeout(),
                properties.requestTimeout(),
                new DestinationGuard(properties.allowPrivateDestinations()));
    }

    @Bean
    RetryPolicy retryPolicy(DispatcherProperties properties) {
        return new RetryPolicy(
                properties.retryDelays(), () -> ThreadLocalRandom.current().nextDouble());
    }

    @Bean
    DestinationPolicy destinationPolicy(DispatcherProperties properties) {
        return new DestinationPolicy(properties.allowedHosts());
    }
}
