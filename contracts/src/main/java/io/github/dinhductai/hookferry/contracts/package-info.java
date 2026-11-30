/**
 * Contracts shared between HookFerry services: message records, exchange and queue names, JSON Schema and examples.
 *
 * <p>This module holds no domain entities, no business logic and no Spring. {@link
 * io.github.dinhductai.hookferry.contracts.Messaging} names the exchanges and headers; each message has a record, a
 * JSON Schema and an example in its own package, such as {@link
 * io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1} (S6).
 */
package io.github.dinhductai.hookferry.contracts;
