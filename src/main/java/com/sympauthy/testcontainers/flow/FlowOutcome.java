package com.sympauthy.testcontainers.flow;

/**
 * The terminal outcome of a {@link InteractiveFlow#drive() link-driven} flow. SympAuthy returns the user
 * to one return URL however the flow ended, and states how in its {@code sympauthy_flow_error} parameter;
 * this is that parameter read as an outcome. An authorization picked up from one of its pages ends on the
 * registry's {@link InteractiveFlowRegistry#redirectUri() redirect URI} instead, whose {@code code} or
 * OAuth2 {@code error} is read the same way.
 */
public enum FlowOutcome {

    /**
     * The flow completed: the return carries no {@code sympauthy_flow_error}, or the redirect a
     * {@code code}.
     */
    SUCCESS,

    /**
     * The user left the flow: {@code sympauthy_flow_error} is {@code auth.interactive_flow_session.cancelled}.
     * Or the redirect's {@code error} is {@code access_denied}, which SympAuthy also answers an authorization
     * that expired or failed once the user was going through its flow, so it reads as this too.
     */
    CANCELED,

    /**
     * The flow failed or expired: {@code sympauthy_flow_error} carries any other code. Or the redirect carries
     * any other {@code error}, which SympAuthy answers only an authorization request it refused before the
     * user was going through its flow.
     */
    FAILED
}
