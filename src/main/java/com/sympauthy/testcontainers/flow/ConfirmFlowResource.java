package com.sympauthy.testcontainers.flow;

import java.util.Map;

/**
 * Parsed {@code GET /api/v1/flow/confirm} response: the action a client or an administrator initiated
 * on the signed-in user's behalf and asked them to approve. Passed to a {@link ConfirmHandler} so a
 * test can decide whether to {@link ConfirmDecision#CONFIRM approve} or {@link ConfirmDecision#CANCEL
 * cancel} it, and assert on who initiated it.
 *
 * <p>While the action is pending, {@link #action()} (e.g. {@code "enroll_mfa"}) is set and
 * {@link #redirectUrl()} is {@code null}; once already confirmed (or when there is no confirm step), only
 * {@link #redirectUrl()} is set. {@link #client()} comes from the session's context rather than the step,
 * and is {@code null} when the context names no client, as when an administrator initiated the action.
 */
public final class ConfirmFlowResource {

    private final String action;
    private final ClientReference client;
    private final String cancelUrl;
    private final String redirectUrl;
    private final Map<String, Object> raw;

    private ConfirmFlowResource(String action, ClientReference client, String cancelUrl, String redirectUrl,
            Map<String, Object> raw) {
        this.action = action;
        this.client = client;
        this.cancelUrl = cancelUrl;
        this.redirectUrl = redirectUrl;
        this.raw = raw;
    }

    static ConfirmFlowResource fromMap(Map<String, Object> map, SessionContext context) {
        return new ConfirmFlowResource(
                str(map.get("action")),
                context.client(),
                str(map.get("cancel_url")),
                str(map.get("redirect_url")),
                map);
    }

    /** The action to confirm (e.g. {@code "enroll_mfa"}), or {@code null} once already confirmed. */
    public String action() {
        return action;
    }

    /**
     * The client that initiated the action, read from the session's context, or {@code null} when the
     * context names none, as when an administrator initiated it.
     */
    public ClientReference client() {
        return client;
    }

    /** The URL the server points to when the action is already confirmed (or there is no confirm step). */
    public String redirectUrl() {
        return redirectUrl;
    }

    /**
     * The URL that leaves the flow from this step — send the browser there and the server redirects it to
     * wherever the session hands the user back — or {@code null} when the server offers no way out of it.
     */
    public String cancelUrl() {
        return cancelUrl;
    }

    /** The full parsed response body. */
    public Map<String, Object> raw() {
        return raw;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
