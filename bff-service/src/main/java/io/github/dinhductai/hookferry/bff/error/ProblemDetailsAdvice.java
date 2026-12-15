package io.github.dinhductai.hookferry.bff.error;

import io.github.dinhductai.hookferry.bff.delivery.InvalidQueryStringException;
import io.github.dinhductai.hookferry.bff.management.BodyTooLargeException;
import io.github.dinhductai.hookferry.bff.relay.ProviderUnavailableException;
import io.github.dinhductai.hookferry.bff.relay.RelayAbortedException;
import io.github.dinhductai.hookferry.bff.relay.SessionEndedException;
import io.github.dinhductai.hookferry.bff.relay.UpstreamFailedException;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps every exception that reaches Spring MVC to Problem Details. The standard Spring MVC errors (404, 405 and so on)
 * come from {@link ResponseEntityExceptionHandler}, completed by {@link Problems}.
 *
 * <p>Nothing logged or answered here contains a request path, a parameter, an upstream address or an exception message.
 */
@RestControllerAdvice
class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    @ExceptionHandler(InvalidQueryStringException.class)
    ResponseEntity<ProblemDetail> invalidQueryString(InvalidQueryStringException invalid, HttpServletRequest request) {
        return Problems.response(
                HttpStatus.BAD_REQUEST,
                "invalid-query-string",
                "The query string must be percent-encoded as RFC 3986 requires.",
                request);
    }

    /** A body to relay to Management is over the BFF's limit (M1-5). */
    @ExceptionHandler(BodyTooLargeException.class)
    ResponseEntity<ProblemDetail> bodyTooLarge(BodyTooLargeException tooLarge, HttpServletRequest request) {
        return Problems.response(
                HttpStatus.CONTENT_TOO_LARGE, "payload-too-large", "The request body is too large.", request);
    }

    /** Keycloak refused to refresh the session's tokens, and the BFF ended the session (M1-4): sign in again. */
    @ExceptionHandler(SessionEndedException.class)
    ResponseEntity<ProblemDetail> sessionEnded(SessionEndedException ended, HttpServletRequest request) {
        return Problems.response(HttpStatus.UNAUTHORIZED, "unauthenticated", "Sign in to use the dashboard.", request);
    }

    /** Keycloak could not refresh the session's tokens (M1-4); the session is kept. Already logged. */
    @ExceptionHandler(ProviderUnavailableException.class)
    ResponseEntity<ProblemDetail> providerUnavailable(ProviderUnavailableException failed, HttpServletRequest request) {
        return Problems.response(
                HttpStatus.SERVICE_UNAVAILABLE,
                "provider-unavailable",
                "The sign-in provider is unavailable. Try again later.",
                request);
    }

    /**
     * Delivery or Management could not be reached, or sent no status line in time. The types are the edge's own for the same
     * failures; the correlationId tells the BFF's answer from the edge's. Already logged by the relay.
     */
    @ExceptionHandler(UpstreamFailedException.class)
    ResponseEntity<ProblemDetail> upstreamFailed(UpstreamFailedException failed, HttpServletRequest request) {
        return switch (failed.failure()) {
            case UNAVAILABLE ->
                Problems.response(
                        HttpStatus.BAD_GATEWAY,
                        "upstream-unavailable",
                        failed.upstream() + " could not be reached. Try again later.",
                        request);
            case TIMEOUT ->
                Problems.response(
                        HttpStatus.GATEWAY_TIMEOUT,
                        "upstream-timeout",
                        failed.upstream() + " did not answer in time. Try again later.",
                        request);
        };
    }

    /**
     * A relayed answer broke off after its status and headers were sent on, so nothing can be answered any more.
     * Rethrown, so that Tomcat closes the connection and the client cannot take the cut-off body for a whole one.
     * Already logged by the relay; Tomcat logs it again, with this exception's fixed message.
     */
    @ExceptionHandler(RelayAbortedException.class)
    void relayAborted(RelayAbortedException aborted) {
        throw aborted;
    }

    /**
     * Redis, the BFF's only data store, failed while a handler read the session (M1-3): the same answer as
     * {@code SessionStoreFailureFilter} gives when it fails before or after the handler.
     */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ProblemDetail> sessionStoreUnavailable(DataAccessException failure, HttpServletRequest request) {
        log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("Session store unavailable");
        return Problems.response(
                HttpStatus.SERVICE_UNAVAILABLE,
                "session-store-unavailable",
                "Sessions cannot be read or saved at the moment. Try again later.",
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
