package io.github.dinhductai.hookferry.bff.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

class AbsoluteTimeoutFilterTest {

    private static final Duration ABSOLUTE = Duration.ofHours(8);

    private static MockHttpSession sessionCreatedAgo(Duration age, Clock clock) {
        MockHttpSession session = new MockHttpSession() {
            @Override
            public long getCreationTime() {
                return clock.millis() - age.toMillis();
            }
        };
        return session;
    }

    private static boolean run(Duration age) throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);
        MockHttpSession session = sessionCreatedAgo(age, clock);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/session");
        request.setSession(session);
        MockFilterChain chain = new MockFilterChain();

        new AbsoluteTimeoutFilter(ABSOLUTE, clock).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("the request always goes on").isNotNull();
        return session.isInvalid();
    }

    @Test
    void keepsASessionYoungerThanTheAbsoluteTimeout() throws Exception {
        assertThat(run(ABSOLUTE.minusMillis(1))).isFalse();
    }

    @Test
    void endsASessionAtTheAbsoluteTimeout() throws Exception {
        assertThat(run(ABSOLUTE)).isTrue();
    }

    @Test
    void goesOnWithoutASession() throws Exception {
        Clock clock = Clock.systemUTC();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/session");
        MockFilterChain chain = new MockFilterChain();

        new AbsoluteTimeoutFilter(ABSOLUTE, clock).doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(request.getSession(false)).isNull();
        assertThat(chain.getRequest()).isNotNull();
    }
}
