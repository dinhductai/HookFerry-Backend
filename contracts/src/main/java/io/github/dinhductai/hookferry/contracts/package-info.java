/**
 * Contracts shared between HookFerry services: message records, exchange and queue names, JSON Schema and examples.
 *
 * <p>This module holds no domain entities, no business logic and no Spring. The first message records arrive with the
 * outbox relay and the idempotent consumer (S6 and S7).
 */
package io.github.dinhductai.hookferry.contracts;
