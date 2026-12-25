package com.sympauthy.testcontainers.flow;

import java.util.List;
import java.util.Map;

import static com.sympauthy.testcontainers.flow.FlowValues.str;
import static com.sympauthy.testcontainers.flow.FlowValues.strings;

/**
 * What frames every step of an interactive flow session, as {@code GET /api/v1/flow/context} answers it:
 * the {@code client} the session was started for ({@code null} when the context names none, as when an
 * administrator started it) and the {@code ui_locales} the authorization request sent (empty when it sent
 * none). The registry reads it once per run and hands it to each step resource it builds.
 */
record SessionContext(ClientReference client, List<String> uiLocales) {

    SessionContext {
        uiLocales = List.copyOf(uiLocales);
    }

    static SessionContext fromMap(Map<String, Object> map) {
        ClientReference client = null;
        if (map.get("client") instanceof Map<?, ?> clientMap) {
            client = new ClientReference(str(clientMap.get("id")), str(clientMap.get("display_name")));
        }
        return new SessionContext(client, strings(map.get("ui_locales")));
    }
}
