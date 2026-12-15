package io.github.dinhductai.hookferry.management.notification;

import java.time.Instant;
import java.util.UUID;

/** A notification due for publishing, as {@link ChangeOutbox#findDue} reads it. */
record DueChange(
        UUID messageId,
        UUID endpointId,
        long configVersion,
        String correlationId,
        Instant occurredAt,
        int publishAttempts) {}
