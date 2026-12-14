package io.github.dinhductai.hookferry.management.internalapi;

import java.util.List;
import java.util.UUID;

/**
 * A list response. An object rather than a bare array, so fields such as a page cursor can be added later.
 *
 * @param configurationEpoch the ID of Management's database (TD-18): another one means versions may have started again
 */
public record EndpointList<T>(UUID configurationEpoch, List<T> endpoints) {}
