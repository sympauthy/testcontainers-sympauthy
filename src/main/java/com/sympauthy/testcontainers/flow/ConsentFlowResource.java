package com.sympauthy.testcontainers.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parsed {@code GET /api/v1/flow/consent} response: the scopes an authorization asks the signed-in user to
 * consent to, all at once. Passed to a {@link ConsentHandler} so a test can {@link ConsentDecision#ACCEPT
 * accept} or {@link ConsentDecision#DECLINE decline} them, and assert on what the page listed.
 *
 * <p>While scopes wait for consent, {@link #scopes()} lists them and {@link #redirectUrl()} is {@code null};
 * once nothing waits, only {@link #redirectUrl()} is set and {@link #scopes()} is empty. {@link #client()}
 * comes from the session's context rather than the step.
 */
public final class ConsentFlowResource {

    private final List<String> scopes;
    private final ClientReference client;
    private final String cancelUrl;
    private final String backUrl;
    private final String redirectUrl;
    private final Map<String, Object> raw;

    private ConsentFlowResource(List<String> scopes, ClientReference client, String cancelUrl, String backUrl,
            String redirectUrl, Map<String, Object> raw) {
        this.scopes = scopes;
        this.client = client;
        this.cancelUrl = cancelUrl;
        this.backUrl = backUrl;
        this.redirectUrl = redirectUrl;
        this.raw = raw;
    }

    static ConsentFlowResource fromMap(Map<String, Object> map, SessionContext context) {
        List<String> scopes = new ArrayList<>();
        if (map.get("scopes") instanceof List<?> list) {
            for (Object scope : list) {
                if (scope != null) {
                    scopes.add(scope.toString());
                }
            }
        }
        return new ConsentFlowResource(
                List.copyOf(scopes),
                context.client(),
                str(map.get("cancel_url")),
                str(map.get("back_url")),
                str(map.get("redirect_url")),
                map);
    }

    /**
     * The identifiers of the scopes the person is asked to consent to, in the order the server listed them.
     * Accepting consents to every one of them; empty once nothing waits for consent.
     */
    public List<String> scopes() {
        return scopes;
    }

    /**
     * The client the authorization is for, read from the session's context, or {@code null} when the context
     * names none.
     */
    public ClientReference client() {
        return client;
    }

    /**
     * The URL that leaves the flow from this step — declining the scopes is sending the browser there, and
     * the server redirects it to wherever the session hands the user back — or {@code null} when the server
     * offers no way out of it.
     */
    public String cancelUrl() {
        return cancelUrl;
    }

    /** The URL of the step before this one, or {@code null} when the server offers no way back. */
    public String backUrl() {
        return backUrl;
    }

    /** The URL the server points to when nothing waits for consent. */
    public String redirectUrl() {
        return redirectUrl;
    }

    /** The full parsed response body. */
    public Map<String, Object> raw() {
        return raw;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
