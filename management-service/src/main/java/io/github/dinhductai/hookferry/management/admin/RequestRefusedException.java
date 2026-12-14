package io.github.dinhductai.hookferry.management.admin;

import org.springframework.http.HttpStatus;

/**
 * An admin API request refused for a reason the caller can fix, answered as Problem Details with this status, code
 * ({@code urn:hookferry:problem:<code>}) and detail. The detail is written for the operator and never quotes a stored
 * value: no token or destination reaches it.
 */
public class RequestRefusedException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    private RequestRefusedException(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    /** 400: the request's body is missing a value or has one that is not allowed. */
    static RequestRefusedException invalid(String detail) {
        return new RequestRefusedException(HttpStatus.BAD_REQUEST, "invalid-request", detail);
    }

    /** 404: no project, or no endpoint, has this ID, or it was deleted. */
    static RequestRefusedException notFound(String what) {
        return new RequestRefusedException(HttpStatus.NOT_FOUND, what + "-not-found", "No " + what + " has this ID.");
    }

    /** 428: a change must say which version it was made from. */
    static RequestRefusedException versionRequired() {
        return new RequestRefusedException(
                HttpStatus.PRECONDITION_REQUIRED,
                "version-required",
                "Send the version you read in If-Match, as the ETag gave it.");
    }

    /** 412: someone changed it since the caller read it. */
    static RequestRefusedException versionMismatch() {
        return new RequestRefusedException(
                HttpStatus.PRECONDITION_FAILED,
                "version-mismatch",
                "It changed since you read it. Load it again and repeat your change.");
    }
}
