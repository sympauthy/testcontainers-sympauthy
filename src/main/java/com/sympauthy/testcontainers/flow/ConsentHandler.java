package com.sympauthy.testcontainers.flow;

/**
 * Decides whether to accept or decline the scopes presented at a {@link FlowStep.Type#CONSENT consent}
 * step, given the {@link ConsentFlowResource} listing them. Return {@link ConsentDecision#ACCEPT} to consent
 * to all of them and continue, or {@link ConsentDecision#DECLINE} to leave the flow. Register with
 * {@code InteractiveFlow.withConsentHandler}.
 */
@FunctionalInterface
public interface ConsentHandler {

    ConsentDecision decide(ConsentFlowResource resource);
}
