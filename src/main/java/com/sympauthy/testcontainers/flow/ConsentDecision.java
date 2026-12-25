package com.sympauthy.testcontainers.flow;

/**
 * A {@link ConsentHandler}'s decision at a {@link FlowStep.Type#CONSENT consent} step. Accepting posts to
 * {@code POST /api/v1/flow/consent} with exactly the scopes the page listed; declining sends the browser
 * to the step's {@link ConsentFlowResource#cancelUrl() cancel_url}, which hands the client back
 * {@code access_denied}. The server offers no consent to some of the scopes and not the others.
 */
public enum ConsentDecision {

    /** Consent to every scope the page listed and continue the flow. */
    ACCEPT,

    /**
     * Leave the flow through the step's {@code cancel_url}. Fails the run when the step offers none, since
     * the server then offers no way out of it.
     */
    DECLINE
}
