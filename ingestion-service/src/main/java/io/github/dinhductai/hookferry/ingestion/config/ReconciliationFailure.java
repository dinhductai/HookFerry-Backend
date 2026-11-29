package io.github.dinhductai.hookferry.ingestion.config;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import org.jspecify.annotations.Nullable;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Why a reconciliation failed, in terms that are safe to log. It is built from the exception instead of logging the
 * exception: messages of HTTP client exceptions quote the URL and the response body, and those of database exceptions
 * can quote values.
 *
 * @param httpStatus Management's status code, when it answered with an error or with a status other than 200
 * @param detail what was wrong with the answer, for {@link Reason#INVALID_RESPONSE} and {@link Reason#REPLICA_CONFLICT}
 * @param errorType the class of the innermost cause, which names the failure without quoting any data
 */
record ReconciliationFailure(
        Reason reason,
        @Nullable Integer httpStatus,
        @Nullable String detail,
        String errorType) {

    enum Reason {
        /** Management refused the internal token (401). */
        UNAUTHORIZED,
        /** Management answered with another error status. */
        ERROR_STATUS,
        /** Management answered with a status other than 200 that is not an error, such as a redirect. */
        UNEXPECTED_STATUS,
        /** No connection, or no complete answer, within the timeouts. */
        TIMEOUT,
        /** Nothing accepted the connection, or the host is unknown. */
        UNREACHABLE,
        /** The connection failed in another way, for example it was reset. */
        IO_ERROR,
        /** The answer is not a valid endpoint list. */
        INVALID_RESPONSE,
        /** Applying the answer would give two endpoints the same ingest token hash. */
        REPLICA_CONFLICT,
        /** Reading or writing the replica failed; the transaction was rolled back. */
        DATABASE,
        /** The thread was interrupted, which happens when the service shuts down during a run. */
        INTERRUPTED,
        UNEXPECTED
    }

    private static final String UNREADABLE_ANSWER = "the answer could not be read as a JSON endpoint list";

    static ReconciliationFailure of(RuntimeException failure) {
        String errorType =
                NestedExceptionUtils.getMostSpecificCause(failure).getClass().getName();
        return switch (failure) {
            case InvalidConfigurationException invalid ->
                new ReconciliationFailure(Reason.INVALID_RESPONSE, null, invalid.getMessage(), errorType);
            case ReplicaConflictException conflict ->
                new ReconciliationFailure(Reason.REPLICA_CONFLICT, null, conflict.getMessage(), errorType);
            case RestClientResponseException response -> {
                int status = response.getStatusCode().value();
                Reason reason = status == 401 ? Reason.UNAUTHORIZED : Reason.ERROR_STATUS;
                yield new ReconciliationFailure(reason, status, null, errorType);
            }
            case UnexpectedStatusException unexpected ->
                new ReconciliationFailure(Reason.UNEXPECTED_STATUS, unexpected.status(), null, errorType);
            case ResourceAccessException io -> new ReconciliationFailure(ofIoFailure(io), null, null, errorType);
            // Any other client failure happens while reading the answer: not JSON, or not the expected shape.
            case RestClientException unreadable ->
                new ReconciliationFailure(Reason.INVALID_RESPONSE, null, UNREADABLE_ANSWER, errorType);
            case DataAccessException database -> new ReconciliationFailure(Reason.DATABASE, null, null, errorType);
            default -> new ReconciliationFailure(Reason.UNEXPECTED, null, null, errorType);
        };
    }

    private static Reason ofIoFailure(ResourceAccessException failure) {
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                return Reason.INTERRUPTED;
            }
            if (cause instanceof HttpTimeoutException) {
                return Reason.TIMEOUT;
            }
            if (cause instanceof ConnectException
                    || cause instanceof NoRouteToHostException
                    || cause instanceof UnknownHostException) {
                return Reason.UNREACHABLE;
            }
        }
        return Reason.IO_ERROR;
    }
}
