package io.github.dinhductai.hookferry.ingestion.config;

/**
 * Management answered with a status other than 200 that is not an error, for example a redirect or 206. The contract
 * answers a list only with 200, so the body is not read. Error statuses (4xx, 5xx) keep Spring's own exceptions.
 */
public class UnexpectedStatusException extends RuntimeException {

    private final int status;

    UnexpectedStatusException(int status) {
        super("Management answered with status " + status + " instead of 200");
        this.status = status;
    }

    public int status() {
        return status;
    }
}
