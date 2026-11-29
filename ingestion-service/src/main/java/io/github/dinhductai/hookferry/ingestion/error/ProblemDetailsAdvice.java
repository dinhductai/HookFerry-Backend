package io.github.dinhductai.hookferry.ingestion.error;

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
                request.getRequestURI());
    }

    /** Anything unexpected: logged once, here, with its correlation ID, and answered without internal details. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception failure, HttpServletRequest request) {
        log.atError().setCause(failure).log("Request failed");
        return Problems.response(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-server-error",
                "The request failed. Quote its correlationId when you report it.",
                request.getRequestURI());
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
        String requestUri = request instanceof ServletWebRequest servlet
                ? servlet.getRequest().getRequestURI()
                : null;
        ResponseEntity<ProblemDetail> response = Problems.response(Problems.complete(problem, requestUri), headers);
        return new ResponseEntity<>(response.getBody(), response.getHeaders(), response.getStatusCode());
    }
}
