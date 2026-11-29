package io.github.dinhductai.hookferry.contracts;

/**
 * RabbitMQ names and AMQP headers shared by every HookFerry message. All of them live in the virtual host that
 * {@code RABBITMQ_DEFAULT_VHOST} names.
 */
public final class Messaging {

    /**
     * Topic exchange for event messages, durable. Ingestion declares it; Delivery binds its queue {@code delivery.events}
     * to it with {@code event.*} (S7).
     */
    public static final String EVENTS_EXCHANGE = "hookferry.events";

    /** The {@code content_type} property of every message: its body is UTF-8 JSON. */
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
