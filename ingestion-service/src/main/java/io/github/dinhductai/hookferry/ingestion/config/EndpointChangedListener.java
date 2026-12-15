package io.github.dinhductai.hookferry.ingestion.config;

import com.rabbitmq.client.Channel;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.config.EndpointChangedV1;
import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes {@code endpoint.changed} messages from {@code ingestion.config} with manual acknowledgement, one at a time
 * (M1-5). The message is a hint that holds no setting, so only its endpoint ID is read; {@link EndpointChangeApplier}
 * fetches the endpoint from Management and applies it.
 *
 * <ul>
 *   <li><b>Applied, already applied, or not to be retried:</b> acknowledged.
 *   <li><b>Unreadable:</b> not schema version 1, or no endpoint ID. Refused without requeue and so dropped: the queue
 *       has no dead-letter queue, because the next reconciliation applies the change anyway.
 *   <li><b>Failed for a reason that may pass</b> (Management, Keycloak or PostgreSQL down): after
 *       {@code notification-retry-delay}, back to the queue, for as long as it takes.
 * </ul>
 *
 * <p>Applying a change twice is harmless, as only a newer version is stored, so no message ID is recorded. If an
 * acknowledgement fails, RabbitMQ delivers the message again once the channel closes.
 */
@Component
public class EndpointChangedListener implements ChannelAwareMessageListener {

    private static final Logger log = LoggerFactory.getLogger(EndpointChangedListener.class);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final Pattern CORRELATION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final EndpointChangeApplier applier;
    private final ConfigReplicaProperties properties;

    public EndpointChangedListener(EndpointChangeApplier applier, ConfigReplicaProperties properties) {
        this.applier = applier;
        this.properties = properties;
    }

    @Override
    public void onMessage(Message message, @Nullable Channel channel) {
        if (channel == null) {
            throw new IllegalStateException("Manual acknowledgement needs the channel");
        }
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        String correlationId = correlationId(message);
        MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
        try {
            UUID endpointId = endpointId(message.getBody());
            if (endpointId == null) {
                log.atWarn().log("Unreadable endpoint.changed message dropped; the reconciliation applies the change");
                settle(channel, deliveryTag, false, false);
                return;
            }
            if (applier.apply(endpointId, correlationId) == EndpointChangeApplier.Result.DONE) {
                settle(channel, deliveryTag, true, false);
                return;
            }
            pause();
            settle(channel, deliveryTag, false, true);
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        }
    }

    /** The endpoint ID of a version 1 message, or {@code null} if the body is not one. Other fields are not used. */
    static @Nullable UUID endpointId(byte[] body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException unreadable) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }
        JsonNode version = root.get("schemaVersion");
        if (version == null || !version.isIntegralNumber() || version.asLong() != EndpointChangedV1.SCHEMA_VERSION) {
            return null;
        }
        JsonNode endpointId = root.get("endpointId");
        if (endpointId == null
                || !endpointId.isString()
                || !UUID_TEXT.matcher(endpointId.stringValue()).matches()) {
            return null;
        }
        return UUID.fromString(endpointId.stringValue());
    }

    private static String correlationId(Message message) {
        Object header = message.getMessageProperties().getHeader(Messaging.CORRELATION_ID_HEADER);
        return header instanceof String value && CORRELATION_ID.matcher(value).matches()
                ? value
                : UUID.randomUUID().toString();
    }

    private void pause() {
        try {
            Thread.sleep(properties.notificationRetryDelay());
        } catch (InterruptedException e) {
            // Stopping: requeue at once.
            Thread.currentThread().interrupt();
        }
    }

    private static void settle(Channel channel, long deliveryTag, boolean acknowledge, boolean requeue) {
        try {
            if (acknowledge) {
                channel.basicAck(deliveryTag, false);
            } else {
                channel.basicNack(deliveryTag, false, requeue);
            }
        } catch (IOException | RuntimeException e) {
            log.atWarn()
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("Settling an endpoint.changed message failed; RabbitMQ delivers it again");
        }
    }
}
