package io.github.dinhductai.hookferry.bff.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Marks every response {@code Cache-Control: no-store}: the BFF relays Delivery's query API, whose answers carry webhook
 * headers and bodies, which no browser or proxy may keep. Delivery marks them too, but the BFF passes on none of
 * Delivery's headers except {@code Content-Type} and {@code Content-Length}, so it sets its own.
 *
 * <p>It covers every response rather than the relayed routes alone. Spring MVC routes encoded and non-canonical
 * spellings of a path ({@code /api/delivery/%65vents}, {@code /api;x=y/delivery/events}), so no check on the raw path
 * could be trusted to recognise them. It is set before the request is handled, so error responses carry it too, and
 * again when the container forwards a failed request to the error page.
 *
 * <p>A request that Tomcat refuses while parsing it, before any filter runs, gets Tomcat's own answer without it.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public final class NoStoreFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        chain.doFilter(request, response);
    }
}
