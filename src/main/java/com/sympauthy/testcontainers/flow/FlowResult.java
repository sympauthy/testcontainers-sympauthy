package com.sympauthy.testcontainers.flow;

import java.util.List;
import java.util.Map;

/**
 * The result of a {@link InteractiveFlow#drive() link-driven} flow — one the test started itself and the run
 * picks up from one of its pages, rather than a {@link InteractiveFlow#run() run} from {@code /authorize}.
 * {@link #stepTypes()} exposes the path taken, {@link #terminalUrl()} the return reached, and
 * {@link #terminalParam(String)} reads its parameters.
 *
 * <p>A server-initiated flow (e.g. an admin- or client-initiated MFA enrollment) ends at its one return URL
 * however it ended, and {@link #outcome()} reads how from the return's {@code sympauthy_flow_error}
 * parameter. {@link #terminalParam(String)} then reads {@code sympauthy_flow}, {@code sympauthy_flow_error}
 * and {@code sympauthy_return_state}.
 *
 * <p>An authorization picked up from one of its pages ends on the registry's
 * {@link InteractiveFlowRegistry#redirectUri() redirect URI} instead, and {@link #outcome()} reads its
 * redirect: an OAuth2 {@code error} is {@link FlowOutcome#CANCELED} when it is {@code access_denied} and
 * {@link FlowOutcome#FAILED} otherwise, and a {@code code} is {@link FlowOutcome#SUCCESS}.
 * {@link #terminalParam(String)} then reads {@code code}, {@code error} and {@code state}.
 *
 * <p>Unlike {@link AuthorizationResult}, the result holds nothing to exchange a code with: the test that
 * started the authorization kept its PKCE verifier, and exchanges the {@code code} with it.
 */
public final class FlowResult {

    private final FlowOutcome outcome;
    private final String terminalUrl;
    private final Map<String, String> terminalParams;
    private final List<FlowStep.Type> stepTypes;

    FlowResult(FlowOutcome outcome, String terminalUrl, Map<String, String> terminalParams,
            List<FlowStep.Type> stepTypes) {
        this.outcome = outcome;
        this.terminalUrl = terminalUrl;
        this.terminalParams = Map.copyOf(terminalParams);
        this.stepTypes = List.copyOf(stepTypes);
    }

    /**
     * How the flow ended, as the return's {@code sympauthy_flow_error} parameter states it, or an
     * authorization's redirect its {@code code} or {@code error}.
     */
    public FlowOutcome outcome() {
        return outcome;
    }

    /** {@code true} when {@link #outcome()} is {@link FlowOutcome#SUCCESS}. */
    public boolean isSuccess() {
        return outcome == FlowOutcome.SUCCESS;
    }

    /** {@code true} when {@link #outcome()} is {@link FlowOutcome#CANCELED}. */
    public boolean isCanceled() {
        return outcome == FlowOutcome.CANCELED;
    }

    /** {@code true} when {@link #outcome()} is {@link FlowOutcome#FAILED}. */
    public boolean isFailed() {
        return outcome == FlowOutcome.FAILED;
    }

    /** The path and query string of the return the flow landed on, without its scheme, host or port. */
    public String terminalUrl() {
        return terminalUrl;
    }

    /**
     * The {@code return_state} the initiating request sent, as the return echoes it in its
     * {@code sympauthy_return_state} parameter, or {@code null} when the return carries none, as an
     * authorization's redirect never does.
     */
    public String returnState() {
        return terminalParams.get("sympauthy_return_state");
    }

    /**
     * A query parameter from the terminal URL (e.g. {@code "sympauthy_flow_error"}), or {@code null} if
     * absent.
     */
    public String terminalParam(String name) {
        return terminalParams.get(name);
    }

    /** The step types this flow traversed, in order (e.g. {@code [CONFIRM, MFA, MFA]}). */
    public List<FlowStep.Type> stepTypes() {
        return stepTypes;
    }
}
