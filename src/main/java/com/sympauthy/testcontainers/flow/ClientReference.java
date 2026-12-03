package com.sympauthy.testcontainers.flow;

/**
 * The client an interactive flow session was started for, as the session's context
 * ({@code GET /api/v1/flow/context}) names it in its {@code client} object. {@link #displayName()} is the
 * name the configuration gives the client ({@code clients.<id>.display-name}), or {@code null} when it
 * gives none or no longer declares the client; a page then shows {@link #id()} instead.
 */
public record ClientReference(String id, String displayName) {
}
