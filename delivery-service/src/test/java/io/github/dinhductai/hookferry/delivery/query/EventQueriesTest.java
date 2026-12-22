package io.github.dinhductai.hookferry.delivery.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredAttempt;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredEvent;
import io.github.dinhductai.hookferry.delivery.query.EventQueryRepository.StoredRun;
import io.github.dinhductai.hookferry.delivery.query.EventQueryStore.EventSnapshot;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Mapping a detached snapshot to the detail answer: masking, encoding, and attempts under their runs. */
class EventQueriesTest {

    private static final Instant T0 = Instant.parse("2026-11-30T10:00:00Z");
    private static final UUID NEWER = UUID.fromString("a0000000-0000-4000-8000-000000000001");
    private static final UUID OLDER = UUID.fromString("b0000000-0000-4000-8000-000000000002");

    @Test
    void masksHeadersAndQueryEncodesBytesAndKeepsAttemptsUnderTheirRunsInOrder() {
        List<List<String>> headers = List.of(
                List.of("Authorization", "Bearer test-only-secret"),
                List.of("X-Test-Only", "kept"),
                List.of("X-Test-Only", "kept again"));
        EventSnapshot snapshot = new EventSnapshot(
                new StoredEvent(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        null,
                        T0,
                        "test-correlation_mapping",
                        null,
                        "token=test-only-secret&page=2",
                        headers,
                        "application/octet-stream",
                        new byte[] {0, (byte) 0xFF},
                        2,
                        "ab"),
                List.of(run(NEWER, "IN_PROGRESS"), run(OLDER, "SUCCEEDED")),
                List.of(
                        attempt(NEWER, 1, null, null, null),
                        attempt(OLDER, 1, "INTERRUPTED", null, null),
                        attempt(
                                OLDER,
                                2,
                                "SUCCEEDED",
                                List.of(
                                        List.of("set-cookie", "test-only-session"),
                                        List.of("content-type", "text/plain")),
                                "ok".getBytes(StandardCharsets.UTF_8))));

        EventDetail detail = EventQueries.detailOf(snapshot);

        assertThat(detail.headers())
                .containsExactly(
                        new HeaderLine("Authorization", "Bearer ***"),
                        new HeaderLine("X-Test-Only", "kept"),
                        new HeaderLine("X-Test-Only", "kept again"));
        assertThat(detail.queryString()).isEqualTo("token=***&page=2");
        assertThat(detail.body()).isEqualTo(new EncodedBytes("base64", "AP8=", 2));
        assertThat(detail.endpointName()).isNull();
        assertThat(detail.sourceIp()).isNull();
        assertThat(detail.runs()).extracting(RunDetail::runId).containsExactly(NEWER, OLDER);
        assertThat(detail.runs().get(0).attempts()).singleElement().satisfies(inFlight -> {
            assertThat(inFlight.outcome()).isNull();
            assertThat(inFlight.finishedAt()).isNull();
            assertThat(inFlight.responseHeaders()).isNull();
            assertThat(inFlight.responseExcerpt()).isNull();
        });
        List<AttemptDetail> ofOlder = detail.runs().get(1).attempts();
        assertThat(ofOlder).extracting(AttemptDetail::attemptNumber).containsExactly(1, 2);
        assertThat(ofOlder.get(1).responseHeaders())
                .containsExactly(new HeaderLine("set-cookie", "***"), new HeaderLine("content-type", "text/plain"));
        assertThat(ofOlder.get(1).responseExcerpt()).isEqualTo(new EncodedBytes("utf-8", "ok", 2));
        // The stored headers are untouched.
        assertThat(headers.getFirst()).containsExactly("Authorization", "Bearer test-only-secret");
    }

    @Test
    void masksTheAdministratorsHeadersInRequestsAndResponses() {
        EventSnapshot snapshot = new EventSnapshot(
                event(List.of(List.of("X-Shop-Id", "test-only-shop"), List.of("X-Other", "kept")), null),
                List.of(run(OLDER, "SUCCEEDED")),
                List.of(attempt(OLDER, 1, "SUCCEEDED", List.of(List.of("x-shop-id", "test-only-reply")), new byte[0])));

        EventDetail detail = EventQueries.detailOf(snapshot, Set.of("x-shop-id"));

        assertThat(detail.headers())
                .containsExactly(new HeaderLine("X-Shop-Id", "***"), new HeaderLine("X-Other", "kept"));
        assertThat(detail.runs().getFirst().attempts().getFirst().responseHeaders())
                .containsExactly(new HeaderLine("x-shop-id", "***"));
    }

    @Test
    void revealsEveryHeaderTheQueryStringAndEachResponsesHeadersExactlyAsStored() {
        List<List<String>> headers = List.of(
                List.of("Authorization", "Bearer test-only-secret"),
                List.of("Cookie", "sid=test-only-cookie"),
                List.of("X-Test-Only", "kept"));
        EventSnapshot snapshot = new EventSnapshot(
                event(headers, "token=test-only-query&page=2"),
                List.of(run(NEWER, "IN_PROGRESS"), run(OLDER, "SUCCEEDED")),
                List.of(
                        attempt(NEWER, 1, null, null, null),
                        attempt(OLDER, 1, "INTERRUPTED", null, null),
                        attempt(
                                OLDER,
                                2,
                                "SUCCEEDED",
                                List.of(List.of("set-cookie", "s=test-only-reply")),
                                "ok".getBytes(StandardCharsets.UTF_8))));

        RevealedEvent revealed = EventQueries.revealedOf(snapshot);

        assertThat(revealed.eventId()).isEqualTo(snapshot.event().eventId());
        assertThat(revealed.headers())
                .containsExactly(
                        new HeaderLine("Authorization", "Bearer test-only-secret"),
                        new HeaderLine("Cookie", "sid=test-only-cookie"),
                        new HeaderLine("X-Test-Only", "kept"));
        assertThat(revealed.queryString()).isEqualTo("token=test-only-query&page=2");
        assertThat(revealed.attempts())
                .as("only attempts that received a response")
                .containsExactly(new RevealedEvent.RevealedAttempt(
                        OLDER, 2, List.of(new HeaderLine("set-cookie", "s=test-only-reply"))));
    }

    @Test
    void revealsNoQueryStringWhenTheRequestHadNone() {
        EventSnapshot snapshot = new EventSnapshot(event(List.of(), null), List.of(), List.of());

        RevealedEvent revealed = EventQueries.revealedOf(snapshot);

        assertThat(revealed.queryString()).isNull();
        assertThat(revealed.headers()).isEmpty();
        assertThat(revealed.attempts()).isEmpty();
    }

    @Test
    void keepsARunWithoutAttemptsAndAnEmptyExcerpt() {
        EventSnapshot snapshot = new EventSnapshot(
                new StoredEvent(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "test-only",
                        T0,
                        "c",
                        "203.0.113.7",
                        "",
                        List.of(),
                        null,
                        new byte[0],
                        0,
                        "e3"),
                List.of(run(NEWER, "QUEUED"), run(OLDER, "FAILED")),
                List.of(attempt(OLDER, 1, "HTTP_ERROR", List.of(), new byte[0])));

        EventDetail detail = EventQueries.detailOf(snapshot);

        assertThat(detail.queryString()).isEmpty();
        assertThat(detail.body()).isEqualTo(new EncodedBytes("utf-8", "", 0));
        assertThat(detail.runs().get(0).attempts()).isEmpty();
        AttemptDetail failed = detail.runs().get(1).attempts().getFirst();
        assertThat(failed.responseHeaders()).isEmpty();
        assertThat(failed.responseExcerpt()).isEqualTo(new EncodedBytes("utf-8", "", 0));
    }

    private static StoredEvent event(List<List<String>> headers, String queryString) {
        return new StoredEvent(
                UUID.randomUUID(),
                UUID.randomUUID(),
                null,
                T0,
                "test-correlation_reveal",
                null,
                queryString,
                headers,
                null,
                new byte[0],
                0,
                "e3");
    }

    private static StoredRun run(UUID runId, String status) {
        return new StoredRun(runId, "INITIAL", status, null, 1, null, T0, status.equals("SUCCEEDED") ? T0 : null);
    }

    private static StoredAttempt attempt(
            UUID runId, int number, String outcome, List<List<String>> responseHeaders, byte[] excerpt) {
        return new StoredAttempt(
                runId,
                number,
                T0,
                outcome == null ? null : T0,
                outcome,
                outcome == null ? null : 200,
                outcome == null ? null : 5,
                responseHeaders,
                excerpt,
                null);
    }
}
