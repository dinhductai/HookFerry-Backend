package io.github.dinhductai.hookferry.contracts.config;

import java.time.Instant;
import java.util.UUID;

/**
 * The {@code endpoint.changed} message, schema version 1 (M1-5). Management publishes one for every change to an
 * endpoint, through its outbox, to {@link io.github.dinhductai.hookferry.contracts.Messaging#CONFIG_EXCHANGE} with the
 * routing key {@link #ROUTING_KEY}. Ingestion and Delivery then fetch that endpoint's settings from Management's
 * internal API and apply them if the version is newer than theirs.
 *
 * <p>It is a hint, never the data: it holds no setting, token, secret or destination, only which endpoint changed and
 * to which version. A lost, late, repeated or reordered message is harmless: a consumer applies only a newer version,
 * and every consumer still reconciles its whole copy every 60 seconds.
 *
 * <p>The JSON Schema ({@value #SCHEMA_RESOURCE}) and an example ({@value #EXAMPLE_RESOURCE}) are resources next to
 * this class. Within version 1, fields are only ever added, and consumers ignore fields they don't know.
 *
 * <p>AMQP properties: {@code message_id} is {@link #messageId}, {@code type} is {@value #MESSAGE_TYPE},
 * {@code content_type} is {@code application/json}, and delivery is persistent.
 *
 * @param schemaVersion always {@value #SCHEMA_VERSION}
 * @param messageId the Broker Message ID: one per outbox record, the same on every re-publish
 * @param messageType always {@value #MESSAGE_TYPE}
 * @param occurredAt when Management committed the change
 * @param correlationId the correlation ID of the admin request that made the change, also the {@code x-correlation-id}
 *     header
 * @param endpointId the endpoint that changed
 * @param configVersion the endpoint's version after the change
 */
public record EndpointChangedV1(
        int schemaVersion,
        UUID messageId,
        String messageType,
        Instant occurredAt,
        String correlationId,
        UUID endpointId,
        long configVersion) {

    public static final int SCHEMA_VERSION = 1;
    public static final String MESSAGE_TYPE = "endpoint.changed";
    public static final String ROUTING_KEY = "endpoint.changed";
    public static final String SCHEMA_RESOURCE = "endpoint-changed-v1.schema.json";
    public static final String EXAMPLE_RESOURCE = "endpoint-changed-v1.example.json";
}
