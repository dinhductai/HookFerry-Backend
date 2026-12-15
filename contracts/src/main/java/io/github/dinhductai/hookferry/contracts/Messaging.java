package io.github.dinhductai.hookferry.contracts;

/**
 * RabbitMQ names and AMQP headers shared by every HookFerry message. All of them live in the virtual host that
 * {@code RABBITMQ_DEFAULT_VHOST} names.
 */
public final class Messaging {

    /**
     * Topic exchange for event messages, durable. Ingestion publishes to it; both Ingestion and Delivery declare it,
     * with the same properties, so either may start first.
     */
    public static final String EVENTS_EXCHANGE = "hookferry.events";

    /** Delivery's queue for event messages: classic, durable, dead-lettering to {@link #DEAD_LETTER_EXCHANGE}. */
    public static final String DELIVERY_EVENTS_QUEUE = "delivery.events";

    /** The binding key of {@link #DELIVERY_EVENTS_QUEUE} on {@link #EVENTS_EXCHANGE}: every event message. */
    public static final String EVENT_MESSAGES_BINDING_KEY = "event.*";

    /** Direct exchange, durable, that receives the messages a consumer refuses. */
    public static final String DEAD_LETTER_EXCHANGE = "hookferry.dlx";

    /** Where {@link #DELIVERY_EVENTS_QUEUE} dead-letters to: classic, durable, read only by people. */
    public static final String DELIVERY_EVENTS_DEAD_LETTER_QUEUE = "delivery.events.dlq";

    /**
     * Topic exchange for configuration messages, durable (M1-5). Management publishes {@code endpoint.changed} to it;
     * Management, Ingestion and Delivery all declare it, with the same properties, so any may start first.
     */
    public static final String CONFIG_EXCHANGE = "hookferry.config";

    /** Ingestion's queue for configuration messages: classic and durable. Ingestion declares it and its binding. */
    public static final String INGESTION_CONFIG_QUEUE = "ingestion.config";

    /** Delivery's queue for configuration messages: classic and durable. Delivery declares it and its binding. */
    public static final String DELIVERY_CONFIG_QUEUE = "delivery.config";

    /** The binding key of both configuration queues on {@link #CONFIG_EXCHANGE}: every endpoint message. */
    public static final String ENDPOINT_MESSAGES_BINDING_KEY = "endpoint.*";

    /** The content_type property of every message: its body is UTF-8 JSON. */
    public static final String CONTENT_TYPE = "application/json";

    /**
     * Header with the correlation ID of the request that produced the message: at most 64 letters, digits, {@code -}
     * or {@code _}. Consumers restore it into their logging context.
     */
    public static final String CORRELATION_ID_HEADER = "x-correlation-id";

    /** Header with the W3C trace context (version 00) captured with the request; sent only when there was one. */
    public static final String TRACEPARENT_HEADER = "traceparent";

    private Messaging() {}
}
