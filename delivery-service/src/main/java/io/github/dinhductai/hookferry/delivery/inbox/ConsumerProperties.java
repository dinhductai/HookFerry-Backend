package io.github.dinhductai.hookferry.delivery.inbox;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the {@code event.accepted} consumer works.
 *
 * @param prefetch how many unacknowledged messages RabbitMQ sends ahead to the one consumer. Each is at most about
 *     11 MB (an 8 MiB body in base64), or up to the broker's 16 MiB limit for messages accepted before that body
 *     limit, so 10 can hold up to about 160 MB in memory while they wait.
 * @param autoStartup whether the consumer starts with the service. Tests switch it off, and start it where they need
 *     it.
 */
@ConfigurationProperties("hookferry.consumer")
public record ConsumerProperties(int prefetch, boolean autoStartup) {

    static final int MAX_PREFETCH = 250;

    public ConsumerProperties {
        if (prefetch < 1 || prefetch > MAX_PREFETCH) {
            throw new IllegalStateException("hookferry.consumer.prefetch must be between 1 and " + MAX_PREFETCH);
        }
    }
}
