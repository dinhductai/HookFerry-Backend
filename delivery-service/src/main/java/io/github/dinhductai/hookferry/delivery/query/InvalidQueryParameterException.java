package io.github.dinhductai.hookferry.delivery.query;

/** A query API parameter is malformed or out of range; the answer is a 400 that names the parameter, never its value. */
public final class InvalidQueryParameterException extends RuntimeException {

    /** The parameters the query API reads. */
    public enum Parameter {
        LIMIT,
        BEFORE,
        EVENT_ID
    }

    private final Parameter parameter;

    InvalidQueryParameterException(Parameter parameter) {
        super("Invalid " + parameter, null, false, false);
        this.parameter = parameter;
    }

    public Parameter parameter() {
        return parameter;
    }
}
