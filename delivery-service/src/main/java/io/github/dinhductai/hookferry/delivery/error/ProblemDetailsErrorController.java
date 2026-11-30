package io.github.dinhductai.hookferry.delivery.error;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The error page, in place of Spring Boot's default, whose body would repeat the request path: Problem Details for the
 * errors that never reach Spring MVC's exception handling, such as a failure in a filter. The correlation and no-store
 * filters run again for this forward, so the problem carries the request's correlation ID and is not cached.
 *
 * <p>Requests that Tomcat refuses while parsing them, before any filter or error page, get Tomcat's own answer.
 */
@RestController
class ProblemDetailsErrorController implements ErrorController {

    @RequestMapping("${server.error.path:${error.path:/error}}")
    ResponseEntity<ProblemDetail> error(HttpServletRequest request) {
        HttpStatus status = statusOf(request);
        // The instance is the fixed "/": the failed request's path is never reflected (see Problems).
        return Problems.response(status, Problems.codeOf(status.value()), null, request);
    }

    private static HttpStatus statusOf(HttpServletRequest request) {
        HttpStatus status = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) instanceof Integer code
                ? HttpStatus.resolve(code)
                : null;
        return status == null ? HttpStatus.INTERNAL_SERVER_ERROR : status;
    }
}
