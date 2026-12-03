package com.sympauthy.testcontainers.flow;

import java.util.Map;

/**
 * The client an interactive flow session was started for, as the session's context
 * ({@code GET /api/v1/flow/context}) names it in its {@code client} object. {@link #displayName()} is the
 * name the configuration gives the client ({@code clients.<id>.display-name}), or {@code null} when it
 * gives none or no longer declares the client; a page then shows {@link #id()} instead.
 */
public record ClientReference(String id, String displayName) {

    /** Reads the {@code client} object of the session's context, or {@code null} when it names no client. */
    static ClientReference fromContext(Map<String, Object> context) {
        if (!(context.get("client") instanceof Map<?, ?> client)) {
            return null;
        }
        return new ClientReference(str(client.get("id")), str(client.get("display_name")));
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
