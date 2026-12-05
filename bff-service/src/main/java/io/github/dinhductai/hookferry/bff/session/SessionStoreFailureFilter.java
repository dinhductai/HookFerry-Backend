package io.github.dinhductai.hookferry.bff.session;

import io.github.dinhductai.hookferry.bff.error.ProblemWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Answers a request whose session could not be read or written because Redis is down (M1-3): 503
 * {@code session-store-unavailable} for the API, and for the two pages the browser opens itself, the sign-in and the
 * callback, a redirect to the Shell's sign-in page with that code. It wraps Spring Session's filter, which reads the
 * session when Spring Security asks for it and writes it before the response is sent.
 *
 * <p>Logged once, with the failure's class only; Lettuce's messages name Redis's address.
 */
public final class SessionStoreFailureFilter extends OncePerRequestFilter {

    static final String CODE = "session-store-unavailable";

    private static final Logger log = LoggerFactory.getLogger(SessionStoreFailureFilter.class);

    private final Function<String, String> dashboard;

    /**
     * @param dashboard builds an absolute dashboard address from a path, for the redirects
     */
    public SessionStoreFailureFilter(Function<String, String> dashboard) {
        this.dashboard = dashboard;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException failure) {
            DataAccessException storeFailure = storeFailure(failure);
            if (storeFailure == null) {
                throw failure;
            }
            log.atWarn()
                    .addKeyValue("errorType", storeFailure.getClass().getName())
                    .log("Session store unavailable");
            if (response.isCommitted()) {
                throw failure;
            }
            response.reset();
            String path = request.getServletPath();
            if ("GET".equals(request.getMethod())
                    && (path.equals("/api/auth/login") || path.equals("/api/auth/callback"))) {
                response.sendRedirect(dashboard.apply("/login?error=" + CODE));
            } else {
                ProblemWriter.write(
                        request,
                        response,
                        HttpStatus.SERVICE_UNAVAILABLE,
                        CODE,
                        "Sessions cannot be read or saved at the moment. Try again later.");
            }
        }
    }

    /** The data-access failure in the cause chain, if any: the BFF's only data store is Redis. */
    static @Nullable DataAccessException storeFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof DataAccessException dataAccess) {
                return dataAccess;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return null;
    }
}
