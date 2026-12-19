package io.github.dinhductai.hookferry.ingestion.status;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * The outbox's waiting webhooks as metrics (M1-10), for the observability profile's dashboard: how many records are
 * PENDING and how long the oldest has waited, in seconds (0 when none waits). Read at each scrape, with the M1-9
 * status query; a failed read gives no value rather than an error.
 */
@Component
class OutboxMetrics implements MeterBinder {

    private final IngestionStatusRepository repository;
    private final Clock clock;

    OutboxMetrics(IngestionStatusRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder("hookferry.outbox.pending", this, OutboxMetrics::pendingCount)
                .description("Accepted webhooks not yet handed to RabbitMQ")
                .register(registry);
        Gauge.builder("hookferry.outbox.oldest.age", this, OutboxMetrics::oldestAgeSeconds)
                .description("How long the oldest waiting webhook has waited")
                .baseUnit("seconds")
                .register(registry);
    }

    private double pendingCount() {
        try {
            return repository.pending().pendingCount();
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }

    private double oldestAgeSeconds() {
        try {
            IngestionStatus status = repository.pending();
            if (status.oldestPendingSince() == null) {
                return 0;
            }
            return Math.max(
                    0,
                    Duration.between(status.oldestPendingSince(), clock.instant())
                                    .toMillis()
                            / 1000.0);
        } catch (RuntimeException e) {
            return Double.NaN;
        }
    }
}
