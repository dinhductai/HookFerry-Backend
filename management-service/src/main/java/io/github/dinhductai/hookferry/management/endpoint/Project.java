package io.github.dinhductai.hookferry.management.endpoint;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A project that has not been deleted: a named group of endpoints.
 *
 * @param version starts at 1 and rises by 1 with every change; the admin API's ETag
 */
public record Project(UUID id, String name, long version, OffsetDateTime createdAt) {}
