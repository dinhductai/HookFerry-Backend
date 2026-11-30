package io.github.dinhductai.hookferry.delivery.inbox;

/**
 * A message that can never be processed, whatever is retried: it goes to the dead-letter queue. The message names the
 * problem and the field, never a value from the message.
 */
public class InvalidMessageException extends RuntimeException {

    /** What is wrong with the message; stable, for logs. */
    public enum Problem {
        /** An AMQP property or header is missing or invalid: message_id, type, content_type or x-correlation-id. */
        INVALID_PROPERTIES,
        /** The body is not one JSON object: invalid JSON or UTF-8, a repeated key, or anything after the object. */
        MALFORMED_JSON,
        /** A required field is absent. */
        MISSING_FIELD,
        /** A field has the wrong JSON type, format or value. */
        INVALID_FIELD,
        /** {@code schemaVersion} is not 1. */
        UNSUPPORTED_SCHEMA_VERSION,
        /** The envelope disagrees with the AMQP properties: message ID, type or correlation ID. */
        PROPERTY_MISMATCH,
        /** The body is not canonical base64, or its size or SHA-256 disagrees with the envelope. */
        INVALID_BODY,
        /** The message is valid, but disagrees with what is stored for its message ID or event ID. */
        CONFLICTING_EVENT
    }

    private final Problem problem;
    private final String field;

    public InvalidMessageException(Problem problem, String field) {
        super(problem + " at " + field);
        this.problem = problem;
        this.field = field;
    }

    public Problem problem() {
        return problem;
    }

    /** Where the problem is: an AMQP property, or a JSON path such as {@code event.bodySha256}. */
    public String field() {
        return field;
    }
}
