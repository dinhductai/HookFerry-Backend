package io.github.dinhductai.hookferry.bff.web;

import io.github.dinhductai.hookferry.bff.error.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses {@code OPTIONS} with 405, as the edge does (TD-59, M1-3): the dashboard is same-origin, so no browser sends a
 * CORS preflight, and Spring MVC would otherwise answer it with 200 and a route's methods. {@code Allow} names the
 * methods the BFF serves at all; each route still answers another one with its own 405.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public final class OptionsRefusalFilter extends OncePerRequestFilter {

    static final String ALLOW = "GET, HEAD, POST";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!"OPTIONS".equals(request.getMethod())) {
            chain.doFilter(request, response);
            return;
        }
        response.setHeader(HttpHeaders.ALLOW, ALLOW);
        ProblemWriter.write(
                request,
                response,
                HttpStatus.METHOD_NOT_ALLOWED,
                "method-not-allowed",
                "The method is not allowed on this path.");
    }
}
