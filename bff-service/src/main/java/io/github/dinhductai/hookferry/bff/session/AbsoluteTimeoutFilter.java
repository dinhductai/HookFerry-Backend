package io.github.dinhductai.hookferry.bff.session;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ends a session that has lasted longer than the absolute timeout, however active it is (M1-3). Spring Session expires
 * an idle session itself; nothing in it bounds an active one. It runs after Spring Session's filter, so the session it
 * reads is the stored one, and before Spring Security's, which then finds no session and treats the request as
 * anonymous: a 401 for the API.
 */
public final class AbsoluteTimeoutFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AbsoluteTimeoutFilter.class);

    private final Duration absoluteTimeout;
    private final Clock clock;

    public AbsoluteTimeoutFilter(Duration absoluteTimeout, Clock clock) {
        this.absoluteTimeout = absoluteTimeout;
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        HttpSession session = request.getSession(false);
        if (session != null && expired(session.getCreationTime())) {
            session.invalidate();
            log.atInfo().log("Session ended at its absolute timeout");
        }
        chain.doFilter(request, response);
    }

    boolean expired(long createdAtMillis) {
        return clock.millis() - createdAtMillis >= absoluteTimeout.toMillis();
    }
}
