package io.github.dinhductai.hookferry.delivery.error;

import io.github.dinhductai.hookferry.delivery.query.EventNotFoundException;
import io.github.dinhductai.hookferry.delivery.query.InvalidQueryParameterException;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps every exception that reaches Spring MVC to Problem Details. The standard Spring MVC errors (404, 405, 406 and so
 * on) come from {@link ResponseEntityExceptionHandler}, completed by {@link Problems}.
 *
 * <p>Nothing logged or answered here contains a request path, a parameter, a stored value or an exception message.
 */
@RestControllerAdvice
class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    /** The detail names the parameter and what it must be, never the value sent. */
    @ExceptionHandler(InvalidQueryParameterException.class)
    ResponseEntity<ProblemDetail> invalidParameter(InvalidQueryParameterException invalid, HttpServletRequest request) {
        return switch (invalid.parameter()) {
            case LIMIT ->
                Problems.response(
                        HttpStatus.BAD_REQUEST,
                        "invalid-limit",
                        "limit must be a whole number from 1 to 200, without leading zeros, sent once.",
                        request);
            case BEFORE ->
                Problems.response(
                        HttpStatus.BAD_REQUEST,
                        "invalid-cursor",
                        "before must be a nextCursor this API returned, sent once.",
                        request);
            case EVENT_ID ->
                Problems.response(
                        HttpStatus.BAD_REQUEST,
                        "invalid-event-id",
                        "The event ID must be a UUID in its 8-4-4-4-12 hexadecimal form.",
                        request);
        };
    }

    /**
     * No token, or one that failed a check (M1-4). The answer never says which check, and the log keeps only the
     * exception's type, at DEBUG: never the token, whose claims an exception message can quote.
     */
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ProblemDetail> unauthenticated(AuthenticationException refused, HttpServletRequest request) {
        log.atDebug().addKeyValue("reason", refused.getClass().getSimpleName()).log("Request not authenticated");
        ResponseEntity<ProblemDetail> problem = Problems.response(
                HttpStatus.UNAUTHORIZED, "unauthenticated", "A valid dashboard token is required.", request);
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(problem.getHeaders());
        headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        return new ResponseEntity<>(problem.getBody(), headers, problem.getStatusCode());
    }

    /**
     * The token could not be checked at all: Keycloak's keys could not be fetched, and none were cached. Logged as a
     * warning with the exception's type only; its message names Keycloak's internal address.
     */
    @ExceptionHandler(AuthenticationServiceException.class)
    ResponseEntity<ProblemDetail> tokenKeysUnavailable(
            AuthenticationServiceException failure, HttpServletRequest request) {
        log.atWarn()
                .addKeyValue("reason", failure.getClass().getSimpleName())
                .log("Token not checked: Keycloak's signing keys are unavailable");
        return Problems.response(
                HttpStatus.SERVICE_UNAVAILABLE,
                "token-keys-unavailable",
                "The token cannot be checked right now. Retry later.",
                request);
    }

    /** A valid token without the role {@code hookferry-admin}, or a path no token opens. */
    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ProblemDetail> forbidden(AccessDeniedException denied, HttpServletRequest request) {
        return Problems.response(HttpStatus.FORBIDDEN, "forbidden", "This request is not allowed.", request);
    }

    @ExceptionHandler(EventNotFoundException.class)
    ResponseEntity<ProblemDetail> eventNotFound(EventNotFoundException notFound, HttpServletRequest request) {
        return Problems.response(HttpStatus.NOT_FOUND, "event-not-found", "No event with this ID is stored.", request);
    }

    /**
     * The database is unavailable: no connection could be had or kept, or a statement ran out of time. Only these are
     * a 503; any other database failure, such as a statement PostgreSQL refuses, is a bug and a 500.
     */
    @ExceptionHandler({
        DataAccessResourceFailureException.class,
        TransientDataAccessResourceException.class,
        QueryTimeoutException.class,
        CannotCreateTransactionException.class
    })
    ResponseEntity<ProblemDetail> storageUnavailable(RuntimeException failure, HttpServletRequest request) {
        log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("Request failed: storage unavailable");
        return Problems.response(
                HttpStatus.SERVICE_UNAVAILABLE,
                "storage-unavailable",
                "Delivery's storage is unavailable. Try again later.",
                request);
    }

    /**
     * Anything unexpected: logged once, here, with its correlation ID, the classes and stack frames of its cause chain
     * and none of their messages (see {@link RedactedFailure}), and answered without internal details.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception failure, HttpServletRequest request) {
        log.atError()
                .addKeyValue("errorType", failure.getClass().getName())
                .setCause(RedactedFailure.of(failure))
                .log("Request failed");
        return Problems.response(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-server-error",
                "The request failed. Quote its correlationId when you report it.",
                request);
    }

    /** Spring's own detail repeats the method and the path. */
    @Override
    protected @Nullable ResponseEntity<Object> handleNoHandlerFoundException(
            NoHandlerFoundException exception, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, "Nothing is served at this path.");
        return handleExceptionInternal(exception, problem, headers, status, request);
    }

    @Override
    protected @Nullable ResponseEntity<Object> handleExceptionInternal(
            Exception exception,
            @Nullable Object body,
            HttpHeaders headers,
            HttpStatusCode statusCode,
            WebRequest request) {
        ProblemDetail problem = body instanceof ProblemDetail detail ? detail : ProblemDetail.forStatus(statusCode);
        HttpServletRequest servletRequest = request instanceof ServletWebRequest servlet ? servlet.getRequest() : null;
        ResponseEntity<ProblemDetail> response = Problems.response(Problems.complete(problem, servletRequest), headers);
        return new ResponseEntity<>(response.getBody(), response.getHeaders(), response.getStatusCode());
    }
}
