package io.github.dinhductai.hookferry.ingestion.correlation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CorrelationIdFilterTest {

    private static final String LONGEST_VALID_ID = "0123456789012345678901234567890123456789012345678901234567890123";
    private static final String ONE_CHARACTER_TOO_LONG = LONGEST_VALID_ID + "4";

    private final CorrelationIdFilter filter = new CorrelationIdFilter();
    private final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health");
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void exposesTheChosenIdToCodeInsideTheRequest() throws Exception {
        request.addHeader(CorrelationIdFilter.HEADER, "not valid!");
        AtomicReference<String> chosen = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> chosen.set(CorrelationIdFilter.chosenFor(request)));

        assertThat(chosen.get()).isEqualTo(response.getHeader(CorrelationIdFilter.HEADER));
        assertUuid(chosen.get());
    }

    @Test
    void refusesToNameAnIdTheFilterNeverChose() {
        assertThatThrownBy(() -> CorrelationIdFilter.chosenFor(new MockHttpServletRequest()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void boundaryIdsHaveTheExpectedLengths() {
        assertThat(LONGEST_VALID_ID).hasSize(64);
        assertThat(ONE_CHARACTER_TOO_LONG).hasSize(65);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "github-delivery_42", LONGEST_VALID_ID})
    void keepsValidIncomingId(String incomingId) throws Exception {
        request.addHeader(CorrelationIdFilter.HEADER, incomingId);

        filter.doFilter(request, response, (req, res) -> {});

        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo(incomingId);
    }

    @Test
    void generatesUuidWhenHeaderIsMissing() throws Exception {
        filter.doFilter(request, response, (req, res) -> {});

        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).satisfies(CorrelationIdFilterTest::assertUuid);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"", "has space", "x\r\nX-Injected: 1", "semi;colon", "unicod\u00e9", ONE_CHARACTER_TOO_LONG})
    void replacesMalformedIdWithUuid(String incomingId) throws Exception {
        request.addHeader(CorrelationIdFilter.HEADER, incomingId);

        filter.doFilter(request, response, (req, res) -> {});

        assertThat(response.getHeader(CorrelationIdFilter.HEADER))
                .isNotEqualTo(incomingId)
                .satisfies(CorrelationIdFilterTest::assertUuid);
    }

    @Test
    void holdsIdInLoggingContextOnlyDuringRequest() throws Exception {
        request.addHeader(CorrelationIdFilter.HEADER, "abc-123");
        AtomicReference<String> seenByChain = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> seenByChain.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        assertThat(seenByChain).hasValue("abc-123");
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void keepsTheSameIdDuringTheErrorDispatch() throws Exception {
        filter.doFilter(request, response, (req, res) -> {});
        String requestId = response.getHeader(CorrelationIdFilter.HEADER);
        simulateErrorDispatch();
        AtomicReference<String> seenByErrorPage = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> seenByErrorPage.set(MDC.get(CorrelationIdFilter.MDC_KEY)));

        assertThat(seenByErrorPage).hasValue(requestId);
        assertThat(response.getHeader(CorrelationIdFilter.HEADER)).isEqualTo(requestId);
        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    @Test
    void clearsLoggingContextWhenRequestFails() {
        FilterChain failingChain = (req, res) -> {
            throw new ServletException("handler failed");
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, failingChain))
                .isInstanceOf(ServletException.class);

        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
    }

    /** What the servlet container does after an error: it forwards the same request to the error page. */
    private void simulateErrorDispatch() {
        request.setDispatcherType(DispatcherType.ERROR);
        request.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, request.getRequestURI());
        request.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 404);
    }

    private static void assertUuid(String value) {
        assertThat(UUID.fromString(value)).hasToString(value);
    }
}
