package io.github.dinhductai.hookferry.delivery.dispatch;

import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The dispatcher's HTTP client and allow-list, each built once from {@link DispatcherProperties}. */
@Configuration(proxyBeanMethods = false)
class DispatchConfiguration {

    /** Closed with the application context, after the dispatcher has stopped. */
    @Bean
    WebhookSender webhookSender(DispatcherProperties properties) {
        return new WebhookSender(
                properties.connectTimeout(), properties.requestTimeout(), SystemDefaultDnsResolver.INSTANCE);
    }

    @Bean
    DestinationPolicy destinationPolicy(DispatcherProperties properties) {
        return new DestinationPolicy(properties.allowedHosts());
    }
}
