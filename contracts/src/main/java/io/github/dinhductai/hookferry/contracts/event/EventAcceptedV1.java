package io.github.dinhductai.hookferry.contracts.event;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The {@code event.accepted} message, schema version 1. Ingestion publishes one for every accepted webhook, through
 * its outbox, to {@link io.github.dinhductai.hookferry.contracts.Messaging#EVENTS_EXCHANGE} with the routing key
 * {@link #ROUTING_KEY}. Delivery stores the event and creates its initial run (S7).
 *
 * <p>The JSON Schema ({@value #SCHEMA_RESOURCE}) and an example ({@value #EXAMPLE_RESOURCE}) are resources next to
 * this class. Within version 1, fields are only ever added, and consumers ignore fields they don't know; a breaking
 * change becomes version 2, consumed alongside version 1.
 *
 * <p>AMQP properties: {@code message_id} is {@link #messageId}, {@code type} is {@value #MESSAGE_TYPE},
 * {@code content_type} is {@code application/json}, and delivery is persistent. A message ID repeats only when the
 * outbox re-publishes the same record, with the same content; Delivery ignores a message ID it has already processed.
 *
 * @param schemaVersion always {@value #SCHEMA_VERSION}
 * @param messageId the Broker Message ID: one per outbox record, the same on every re-publish
 * @param messageType always {@value #MESSAGE_TYPE}
 * @param occurredAt when Ingestion accepted the event and created the outbox record
 * @param correlationId the correlation ID of the webhook request, also sent as the {@code x-correlation-id} header
 * @param event the accepted webhook, exactly as it was received
 * @param provider {@code null} for Generic endpoints; GitHub's details from M2
 */
public record EventAcceptedV1(
        int schemaVersion,
        UUID messageId,
        String messageType,
        Instant occurredAt,
        String correlationId,
        Event event,
        Provider provider) {

    public static final int SCHEMA_VERSION = 1;
    public static final String MESSAGE_TYPE = "event.accepted";
    public static final String ROUTING_KEY = "event.accepted";
    public static final String SCHEMA_RESOURCE = "event-accepted-v1.schema.json";
    public static final String EXAMPLE_RESOURCE = "event-accepted-v1.example.json";

    /**
     * The webhook as Ingestion received and stored it.
     *
     * @param eventId the HookFerry Event ID from the 200 response
     * @param endpointId the endpoint whose token was in the path
     * @param receivedAt when Ingestion received the request
     * @param sourceIp the TCP peer address, or {@code null}; forwarded headers are not trusted
     * @param method always {@code POST}
     * @param queryString the raw query string, or {@code null}; for inspection only, never forwarded
     * @param headers every header line in arrival order as {@code [name, value]} pairs, duplicates kept
     * @param contentType the {@code Content-Type} header, or {@code null}
     * @param bodyBase64 the exact body bytes in standard base64 with padding; an empty body is {@code ""}
     * @param bodySize the number of body bytes
     * @param bodySha256 SHA-256 over the body bytes, as 64 lowercase hexadecimal characters
     */
    public record Event(
            UUID eventId,
            UUID endpointId,
            Instant receivedAt,
            String sourceIp,
            String method,
            String queryString,
            List<List<String>> headers,
            String contentType,
            String bodyBase64,
            int bodySize,
            String bodySha256) {}

    /**
     * Where a provider's own delivery came from (M2). Always {@code null} in the walking skeleton.
     *
     * @param type the provider, such as {@code GITHUB}
     * @param deliveryId the provider's delivery ID, such as {@code X-GitHub-Delivery}
     * @param eventType the provider's event type, such as {@code push}
     */
    public record Provider(String type, String deliveryId, String eventType) {}
}
