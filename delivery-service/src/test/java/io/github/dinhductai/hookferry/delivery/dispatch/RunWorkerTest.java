package io.github.dinhductai.hookferry.delivery.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Claim;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Recorded;
import io.github.dinhductai.hookferry.delivery.dispatch.RunWorker.Pass;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;

/**
 * The worker's branches that a real destination and database cannot be made to take on purpose, with test doubles
 * for the store and the sender. The integration tests cover the same pass end to end.
 */
class RunWorkerTest {

    private static final ClaimedAttempt ATTEMPT = new ClaimedAttempt(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "INITIAL",
            1,
            "http://localhost:8099/test-only-hook",
            "test-correlation_worker",
            TestRuns.HEADERS,
            new byte[] {1},
            Duration.ofSeconds(3));

    private final RunDispatchStore store = mock(RunDispatchStore.class);
    private final WebhookSender sender = mock(WebhookSender.class);
    private final RunWorker worker = new RunWorker(store, new DestinationPolicy(List.of("localhost")), sender);

    @BeforeEach
    void aClaimedAttemptAndAnOuterCorrelationId() {
        when(store.claimNext()).thenReturn(new Claim.Started(ATTEMPT));
        MDC.put(CorrelationIdFilter.MDC_KEY, "test-correlation_outer");
    }

    @AfterEach
    void clearTheLoggingContext() {
        MDC.clear();
    }

    @Test
    void finishesTheRunWhenSendingFailsUnexpectedlyInsteadOfLeavingItInProgress() throws Exception {
        when(sender.send(any(), any(), any(), any())).thenThrow(new IllegalStateException("test-only bug"));
        when(store.record(ATTEMPT, AttemptResult.unexpected())).thenReturn(Recorded.SUCCEEDED);

        assertThat(worker.runOnce()).isEqualTo(Pass.WORKED);

        verify(store).record(ATTEMPT, AttemptResult.unexpected());
    }

    @Test
    void sendsOnceAndReportsAnOutcomeThatCouldNotBeStored() throws Exception {
        AttemptResult delivered = AttemptResult.responded(200, 5, List.of(), new byte[0], null);
        when(sender.send(any(), any(), any(), any())).thenReturn(delivered);
        when(store.record(ATTEMPT, delivered)).thenThrow(new DataAccessResourceFailureException("test-only"));

        assertThat(worker.runOnce()).isEqualTo(Pass.NOT_RECORDED);

        verify(sender, times(1)).send(any(), any(), any(), any());
        verify(store, times(1)).record(any(), any());
    }

    @Test
    void leavesTheRunToRecoveryWhateverMadeTheRecordingFail() throws Exception {
        AttemptResult delivered = AttemptResult.responded(200, 5, List.of(), new byte[0], null);
        when(sender.send(any(), any(), any(), any())).thenReturn(delivered);
        when(store.record(ATTEMPT, delivered)).thenThrow(new IllegalStateException("test-only"));

        assertThat(worker.runOnce()).isEqualTo(Pass.NOT_RECORDED);

        verify(sender, times(1)).send(any(), any(), any(), any());
    }

    @Test
    void recordsNothingWhenInterruptedWhileSending() throws Exception {
        when(sender.send(any(), any(), any(), any())).thenThrow(new InterruptedException());

        assertThatThrownBy(worker::runOnce).isInstanceOf(InterruptedException.class);

        verify(store, never()).record(any(), any());
    }

    @Test
    void holdsTheRunsCorrelationIdOnlyWhileItSendsIt() throws Exception {
        when(sender.send(any(), any(), any(), any())).thenAnswer(invocation -> {
            assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isEqualTo("test-correlation_worker");
            return AttemptResult.responded(200, 5, List.of(), new byte[0], null);
        });
        when(store.record(any(), any())).thenReturn(Recorded.SUCCEEDED);

        worker.runOnce();

        assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isEqualTo("test-correlation_outer");
        verify(sender).send(any(), any(), any(), eq(ATTEMPT.timeout()));
    }

    @Test
    void neverSendsToADestinationOutsideTheAllowList() throws Exception {
        ClaimedAttempt elsewhere = new ClaimedAttempt(
                ATTEMPT.runId(),
                ATTEMPT.eventId(),
                "INITIAL",
                1,
                "http://evil.example/hook",
                "test-correlation_worker",
                TestRuns.HEADERS,
                new byte[] {1},
                Duration.ofSeconds(3));
        when(store.claimNext()).thenReturn(new Claim.Started(elsewhere));
        when(store.record(any(), any())).thenReturn(Recorded.SUCCEEDED);

        worker.runOnce();

        verify(sender, never()).send(any(), any(), any(), any());
        verify(store).record(elsewhere, AttemptResult.blocked(ErrorDetail.HOST_NOT_ALLOWED));
    }
}
