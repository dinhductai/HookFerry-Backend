package io.github.dinhductai.hookferry.management.error;

import io.github.dinhductai.hookferry.management.admin.RequestRefusedException;
import io.github.dinhductai.hookferry.management.endpoint.EndpointNotFoundException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Maps every exception that reaches Spring MVC, and the refusals of Spring Security, to Problem Details. The
 * standard Spring MVC errors (400, 404, 405, 406 and so on) come from {@link ResponseEntityExceptionHandler}, completed
 * with a type and the correlation ID.
 */
@RestControllerAdvice
class ProblemDetailsAdvice extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailsAdvice.class);

    @ExceptionHandler(EndpointNotFoundException.class)
    ProblemDetail endpointNotFound(EndpointNotFoundException exception) {
        return Problems.of(HttpStatus.NOT_FOUND, "endpoint-not-found", "No endpoint has this ID.");
    }

    /** An admin API request the caller can fix: its own status, code and detail. */
    @ExceptionHandler(RequestRefusedException.class)
    ResponseEntity<ProblemDetail> refused(RequestRefusedException exception) {
        return ResponseEntity.status(exception.status())
                .body(Problems.of(exception.status(), exception.code(), exception.getMessage()));
    }

    /**
     * No token, or one that failed a check. The answer never says which check, and the log keeps only the exception's
     * type, at DEBUG: never the token, whose claims an exception message can quote.
     */
    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ProblemDetail> unauthenticated(AuthenticationException exception) {
        log.atDebug()
                .addKeyValue("reason", exception.getClass().getSimpleName())
                .log("Request not authenticated");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                .body(Problems.of(
                        HttpStatus.UNAUTHORIZED, "unauthenticated", "A valid service-account token is required."));
    }

    /**
     * The token could not be checked at all: Keycloak's keys could not be fetched, and none were cached. Logged as a
     * warning with the exception's type only; its message names Keycloak's internal address.
     */
    @ExceptionHandler(AuthenticationServiceException.class)
    ProblemDetail tokenKeysUnavailable(AuthenticationServiceException exception) {
        log.atWarn()
                .addKeyValue("reason", exception.getClass().getSimpleName())
                .log("Token not checked: Keycloak's signing keys are unavailable");
        return Problems.of(
                HttpStatus.SERVICE_UNAVAILABLE,
                "token-keys-unavailable",
                "The token cannot be checked right now. Retry later.");
    }

    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail forbidden(AccessDeniedException exception) {
        return Problems.of(HttpStatus.FORBIDDEN, "forbidden", "This request is not allowed.");
    }

    /** Anything unexpected: logged once, here, with its correlation ID, and answered without internal details. */
    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception exception) {
        log.atError().setCause(exception).log("Request failed");
        return Problems.of(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-server-error",
                "The request failed. Quote its correlationId when you report it.");
    }

    @Override
    protected @Nullable ResponseEntity<Object> handleExceptionInternal(
            Exception exception,
            @Nullable Object body,
            HttpHeaders headers,
            HttpStatusCode statusCode,
            WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            Problems.complete(problem);
        }
        return super.handleExceptionInternal(exception, body, headers, statusCode, request);
    }
}
