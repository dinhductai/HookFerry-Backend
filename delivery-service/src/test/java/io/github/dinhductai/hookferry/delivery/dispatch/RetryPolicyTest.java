package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.dispatch.RetryPolicy.Decision;
import io.github.dinhductai.hookferry.delivery.dispatch.RetryPolicy.Decision.Finish;
import io.github.dinhductai.hookferry.delivery.dispatch.RetryPolicy.Decision.RetryAt;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class RetryPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final List<Duration> DELAYS = List.of(
            Duration.ofSeconds(10),
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(6));

    /** 0.5 is the middle of the jitter: exactly the schedule. */
    private final RetryPolicy policy = new RetryPolicy(DELAYS, () -> 0.5);

    @ParameterizedTest
    @ValueSource(ints = {200, 201, 204, 299})
    void succeedsOnEvery2xx(int status) {
        assertThat(policy.after(answered(status), 1, NOW)).isEqualTo(new Finish("SUCCEEDED"));
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 429, 500, 502, 503, 504, 599})
    void repeatsStatusesThatMayPass(int status) {
        assertThat(policy.after(answered(status), 1, NOW)).isEqualTo(retryIn(Duration.ofSeconds(10)));
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 307, 400, 401, 404, 409, 410, 422, 600})
    void failsAtOnceOnEveryOtherStatus(int status) {
        assertThat(policy.after(answered(status), 1, NOW)).isEqualTo(new Finish("FAILED"));
    }

    @ParameterizedTest
    @EnumSource(names = {"DNS_FAILED", "CONNECT_FAILED", "TLS_FAILED", "CONNECTION_LOST", "UNEXPECTED_FAILURE"})
    void repeatsConnectionErrors(ErrorDetail detail) {
        assertThat(policy.after(AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, detail, 5), 1, NOW))
                .isEqualTo(retryIn(Duration.ofSeconds(10)));
    }

    @Test
    void repeatsTimeouts() {
        assertThat(policy.after(
                        AttemptResult.failed(AttemptOutcome.TIMEOUT, ErrorDetail.RESPONSE_TIMEOUT, 10_000), 1, NOW))
                .isEqualTo(retryIn(Duration.ofSeconds(10)));
    }

    @Test
    void failsAtOnceOnACertificateErrorAndOnABlockedRequest() {
        assertThat(policy.after(
                        AttemptResult.failed(AttemptOutcome.CONNECTION_ERROR, ErrorDetail.TLS_CERTIFICATE_INVALID, 5),
                        1,
                        NOW))
                .isEqualTo(new Finish("FAILED"));
        assertThat(policy.after(AttemptResult.blocked(ErrorDetail.DESTINATION_BLOCKED), 1, NOW))
                .isEqualTo(new Finish("FAILED"));
    }

    @Test
    void followsTheScheduleAndIsExhaustedAfterTheLastAttempt() {
        for (int used = 1; used <= DELAYS.size(); used++) {
            assertThat(policy.after(answered(503), used, NOW)).isEqualTo(retryIn(DELAYS.get(used - 1)));
        }
        assertThat(policy.after(answered(503), DELAYS.size() + 1, NOW)).isEqualTo(new Finish("EXHAUSTED"));
        assertThat(policy.after(answered(404), DELAYS.size() + 1, NOW)).isEqualTo(new Finish("FAILED"));
    }

    @Test
    void neverRepeatsWithoutWaits() {
        assertThat(new RetryPolicy(List.of(), () -> 0.5).after(answered(503), 1, NOW))
                .isEqualTo(new Finish("EXHAUSTED"));
    }

    @Test
    void variesEachWaitByATenthEitherWay() {
        assertThat(new RetryPolicy(DELAYS, () -> 0).after(answered(503), 1, NOW))
                .isEqualTo(retryIn(Duration.ofSeconds(9)));
        assertThat(new RetryPolicy(DELAYS, () -> 1).after(answered(503), 1, NOW))
                .isEqualTo(retryIn(Duration.ofSeconds(11)));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "30                            | 30",
                "' 30 '                        | 30",
                "3                             | 10",
                "0                             | 10",
                "21601                         | 21600",
                "99999999999999999999          | 21600",
                "Tue, 22 Dec 2026 10:00:45 GMT | 45",
                "Tue, 22 Dec 2026 09:00:00 GMT | 10",
                "Fri, 25 Dec 2026 10:00:00 GMT | 21600",
                "soon                          | 10",
                "-5                            | 10",
                "''                            | 10"
            })
    void waitsTheLongerOfTheScheduleAndRetryAfterUpToTheLongestWait(String retryAfter, long seconds) {
        for (int status : List.of(429, 503)) {
            assertThat(policy.after(answered(status, retryAfter), 1, NOW))
                    .isEqualTo(retryIn(Duration.ofSeconds(seconds)));
        }
    }

    @Test
    void ignoresRetryAfterOnOtherStatuses() {
        assertThat(policy.after(answered(500, "30"), 1, NOW)).isEqualTo(retryIn(Duration.ofSeconds(10)));
    }

    private static Decision retryIn(Duration wait) {
        return new RetryAt(NOW.plus(wait));
    }

    private static AttemptResult answered(int status) {
        return AttemptResult.responded(status, 5, List.of(), new byte[0], null);
    }

    private static AttemptResult answered(int status, String retryAfter) {
        return AttemptResult.responded(status, 5, List.of(List.of("retry-after", retryAfter)), new byte[0], null);
    }
}
