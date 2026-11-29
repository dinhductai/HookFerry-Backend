package io.github.dinhductai.hookferry.ingestion.correlation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives every HTTP request a correlation ID, so that all log lines written for the request can be found together.
 *
 * <p>A caller's {@value #HEADER} is kept only if it is 1 to 64 letters, digits, {@code -} or {@code _}; otherwise a
 * random UUID is used. The ID is echoed in the response header and held in the logging context under
 * {@value #MDC_KEY} for the duration of the request.
 *
 * <p>The filter also runs when the servlet container forwards a failed request to the error page, and reuses the ID
 * it chose for that request, so the error response and anything logged while producing it carry the same ID.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-ID";
    public static final String MDC_KEY = "correlationId";

    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** Holds the chosen ID on the request, for the error dispatch that may follow. */
    private static final String ID_ATTRIBUTE = CorrelationIdFilter.class.getName() + ".ID";

    /**
     * The ID this filter chose for the request, for code that stores it, such as the webhook intake. Reusing it keeps
     * the stored ID, the response header and every log line of the request the same.
     *
     * @throws IllegalStateException if the filter has not run for this request
     */
    public static String chosenFor(HttpServletRequest request) {
        if (request.getAttribute(ID_ATTRIBUTE) instanceof String chosen) {
            return chosen;
        }
        throw new IllegalStateException("The correlation filter has not run for this request");
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String correlationId = request.getAttribute(ID_ATTRIBUTE) instanceof String chosen
                ? chosen
                : acceptOrGenerate(request.getHeader(HEADER));
        request.setAttribute(ID_ATTRIBUTE, correlationId);
        response.setHeader(HEADER, correlationId);
        MDC.put(MDC_KEY, correlationId);
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    private static String acceptOrGenerate(@Nullable String candidate) {
        if (candidate != null && VALID_ID.matcher(candidate).matches()) {
            return candidate;
        }
        return UUID.randomUUID().toString();
    }
}
