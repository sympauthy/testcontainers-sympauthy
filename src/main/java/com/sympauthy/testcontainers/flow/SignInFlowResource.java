package com.sympauthy.testcontainers.flow;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Parsed {@code GET /api/v1/flow/sign-in} response: what the server offers on the sign-in step. Passed
 * to a {@link SignInHandler} so a test can branch on what the server advertises (password identifiers,
 * third-party providers, whether a sign-up cross-link exists). {@link #raw()} exposes the full body for
 * anything not surfaced here.
 *
 * <p>The server omits null fields entirely, so {@link #passwordEnabled()} reflects whether the
 * {@code password} object was present and {@link #signUpRedirectUrl()} is {@code null} when the flow
 * offers no sign-up cross-link.
 */
public final class SignInFlowResource {

    /** A third-party login provider advertised by the sign-in step. */
    public record Provider(String id, String name, String authorizeUrl) {
    }

    private final boolean passwordEnabled;
    private final List<Claim> passwordIdentifierClaims;
    private final List<Provider> providers;
    private final String signUpRedirectUrl;
    private final ClientReference client;
    private final String cancelUrl;
    private final Map<String, Object> raw;

    private SignInFlowResource(
            boolean passwordEnabled,
            List<Claim> passwordIdentifierClaims,
            List<Provider> providers,
            String signUpRedirectUrl,
            ClientReference client,
            String cancelUrl,
            Map<String, Object> raw) {
        this.passwordEnabled = passwordEnabled;
        this.passwordIdentifierClaims = List.copyOf(passwordIdentifierClaims);
        this.providers = List.copyOf(providers);
        this.signUpRedirectUrl = signUpRedirectUrl;
        this.client = client;
        this.cancelUrl = cancelUrl;
        this.raw = raw;
    }

    @SuppressWarnings("unchecked")
    static SignInFlowResource fromMap(Map<String, Object> map, SessionContext context) {
        Map<String, Object> password = asMap(map.get("password"));
        boolean passwordEnabled = map.get("password") instanceof Map<?, ?>;

        List<Claim> identifierClaims = new ArrayList<>();
        if (password.get("identifier_claims") instanceof List<?> ids) {
            for (Object element : ids) {
                if (element instanceof Map<?, ?> claimMap) {
                    identifierClaims.add(Claim.fromMap((Map<String, Object>) claimMap));
                }
            }
        }

        List<Provider> providers = new ArrayList<>();
        if (map.get("providers") instanceof List<?> providerList) {
            for (Object element : providerList) {
                if (element instanceof Map<?, ?> providerMap) {
                    providers.add(new Provider(
                            str(providerMap.get("id")),
                            str(providerMap.get("name")),
                            str(providerMap.get("authorize_url"))));
                }
            }
        }

        return new SignInFlowResource(
                passwordEnabled,
                identifierClaims,
                providers,
                str(map.get("sign_up_redirect_url")),
                context.client(),
                str(map.get("cancel_url")),
                map);
    }

    /** Whether the sign-in step accepts a password (the {@code password} object was present). */
    public boolean passwordEnabled() {
        return passwordEnabled;
    }

    /**
     * The claims that identify a user for password sign-in (e.g. {@code email}), each with its full
     * metadata ({@code id}, {@code required}, {@code name}, {@code type}, {@code group}).
     */
    public List<Claim> passwordIdentifierClaims() {
        return passwordIdentifierClaims;
    }

    /** The third-party providers the sign-in step advertises. */
    public List<Provider> providers() {
        return providers;
    }

    /** The URL of the sign-up page the flow cross-links to, or {@code null} when sign-up is not offered. */
    public String signUpRedirectUrl() {
        return signUpRedirectUrl;
    }

    /**
     * The client the session was started for, read from the session's context, or {@code null} when the
     * context names none, as when an administrator started the flow.
     */
    public ClientReference client() {
        return client;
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
