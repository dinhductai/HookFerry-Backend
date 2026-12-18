package io.github.dinhductai.hookferry.ingestion.status;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * The webhooks accepted but not yet handed to RabbitMQ (M1-9): their outbox records are still PENDING, for example
 * while RabbitMQ is down. They are stored, so none is lost; they are forwarded once RabbitMQ is back.
 *
 * @param pendingCount how many records wait
 * @param oldestPendingSince when the oldest of them was accepted, or {@code null} when none waits
 */
public record IngestionStatus(long pendingCount, @Nullable Instant oldestPendingSince) {}
