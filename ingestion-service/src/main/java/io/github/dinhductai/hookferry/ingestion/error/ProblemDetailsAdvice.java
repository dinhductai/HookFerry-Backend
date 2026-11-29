package io.github.dinhductai.hookferry.ingestion.error;

import io.github.dinhductai.hookferry.ingestion.intake.PayloadTooLargeException;
import io.github.dinhductai.hookferry.ingestion.intake.UnknownEndpointException;
import io.github.dinhductai.hookferry.ingestion.intake.UnreadableBodyException;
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
import org.springframework.transaction.TransactionException;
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
 * <p>Nothing logged or answered here contains a request path, a body, a header value or an exception message.
 */
@RestControllerAdvice
class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    /** FR-12: unknown, rotated, disabled and deleted endpoints get the same answer, and nothing is stored. */
    @ExceptionHandler(UnknownEndpointException.class)
    ResponseEntity<ProblemDetail> unknownEndpoint(UnknownEndpointException exception, HttpServletRequest request) {
        return Problems.response(
                HttpStatus.NOT_FOUND, "endpoint-not-found", "No endpoint accepts webhooks at this address.", request);
    }

    /** FR-13: the body is over the limit; nothing is stored. The controller has logged the rejection. */
    @ExceptionHandler(PayloadTooLargeException.class)
    ResponseEntity<ProblemDetail> payloadTooLarge(PayloadTooLargeException tooLarge, HttpServletRequest request) {
        return Problems.response(
                HttpStatus.CONTENT_TOO_LARGE,
                "payload-too-large",
                "The body is larger than the limit of " + tooLarge.limitBytes() + " bytes.",
                request);
    }

    /** The client stopped sending, so the answer most likely never reaches it; nothing is stored. */
    @ExceptionHandler(UnreadableBodyException.class)
    ResponseEntity<ProblemDetail> unreadableBody(UnreadableBodyException exception, HttpServletRequest request) {
        log.atInfo().log("Webhook body could not be read");
        return Problems.response(HttpStatus.BAD_REQUEST, "bad-request", "The request body could not be read.", request);
    }

    /**
     * The database could not be reached, a statement failed, or the commit failed: nothing was acknowledged. A failure
     * around the commit can leave its outcome unknown to this service, so a 503 does not prove that nothing was stored.
     */
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ProblemDetail> storageUnavailable(RuntimeException failure, HttpServletRequest request) {
        log.atWarn().addKeyValue("errorType", failure.getClass().getName()).log("Request failed: storage unavailable");
        return Problems.response(
                HttpStatus.SERVICE_UNAVAILABLE,
                "storage-unavailable",
                "The webhook was not accepted because storage is unavailable. Send it again later.",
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

    /** Spring's own detail repeats the method and the path, which for a webhook holds its token. */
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
