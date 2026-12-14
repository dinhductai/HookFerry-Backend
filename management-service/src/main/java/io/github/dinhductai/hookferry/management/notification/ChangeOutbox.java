package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.management.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Records that an endpoint changed, for the {@code endpoint.changed} relay (M1-5). It must run in the transaction
 * that made the change, so a change and its notification commit together or not at all.
 */
@Repository
public class ChangeOutbox {

    /** Changes made outside a request, such as the development seed, have no correlation ID of their own. */
    static final String NO_REQUEST = "management-change";

    private final JdbcClient jdbc;
    private final Clock clock;

    public ChangeOutbox(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Records the endpoint's new version, due at once, with the current request's correlation ID. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Endpoint changed) {
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        jdbc.sql("""
                        insert into change_outbox (message_id, endpoint_id, config_version, correlation_id, occurred_at,
                                                   next_attempt_at)
                        values (:messageId, :endpointId, :configVersion, :correlationId, :now, :now)
                        """)
                .param("messageId", UUID.randomUUID())
                .param("endpointId", changed.id())
                .param("configVersion", changed.configVersion())
                .param("correlationId", correlationId == null ? NO_REQUEST : correlationId)
                .param("now", now)
                .update();
    }
}
