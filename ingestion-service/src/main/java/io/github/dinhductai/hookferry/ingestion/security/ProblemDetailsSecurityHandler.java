package io.github.dinhductai.hookferry.ingestion.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Answers the requests that Spring Security refuses (401 and 403) through Spring MVC's exception handling, so they get
 * the same Problem Details as every other error, from one place: {@code ProblemDetailsAdvice}.
 */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Component
class ProblemDetailsSecurityHandler implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final HandlerExceptionResolver exceptionResolver;

    ProblemDetailsSecurityHandler(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) {
        this.exceptionResolver = exceptionResolver;
    }

    @Override
    public void commence(
            HttpServletRequest request, HttpServletResponse response, AuthenticationException authException)
            throws IOException {
        refuse(request, response, authException, HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Override
    public void handle(
            HttpServletRequest request, HttpServletResponse response, AccessDeniedException accessDeniedException)
            throws IOException {
        refuse(request, response, accessDeniedException, HttpServletResponse.SC_FORBIDDEN);
    }

    /** If the problem cannot be written, the refusal still never ends as a 200: the error page answers instead. */
    private void refuse(HttpServletRequest request, HttpServletResponse response, Exception exception, int status)
            throws IOException {
        if (exceptionResolver.resolveException(request, response, null, exception) == null) {
            response.sendError(status);
        }
    }
}
