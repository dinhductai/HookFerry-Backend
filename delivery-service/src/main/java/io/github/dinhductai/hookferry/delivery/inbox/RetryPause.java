package io.github.dinhductai.hookferry.delivery.inbox;

import java.time.Duration;

/** Waits before a message goes back to the queue. The service sleeps; tests record the pauses instead. */
@FunctionalInterface
public interface RetryPause {

    /**
     * @throws InterruptedException if the consumer is stopping; the message then goes back to the queue at once
     */
    void pause(Duration duration) throws InterruptedException;
}
