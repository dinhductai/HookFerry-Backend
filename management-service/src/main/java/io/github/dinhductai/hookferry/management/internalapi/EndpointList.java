package io.github.dinhductai.hookferry.management.internalapi;

import java.util.List;

/** A list response. An object rather than a bare array, so fields such as a page cursor can be added later. */
public record EndpointList<T>(List<T> endpoints) {}
