package com.sympauthy.testcontainers.flow;

import com.sympauthy.testcontainers.AbstractSympauthyContainerIT;
import com.sympauthy.testcontainers.Client;
import com.sympauthy.testcontainers.SympauthyContainer;
import com.sympauthy.testcontainers.client.TokenResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Walks the consent page of a real server, both ways. A third-party client's authorization is always asked
 * for consent, so the page is reached for one asking a consentable scope ({@code email}). Accepting proves
 * the mock answers the page as the server reads it — the run goes on to a code the client exchanges.
 * Declining proves the browser leaves through the step's {@code cancel_url} and reaches the client's
 * callback without a code; {@code prompt=consent} brings the page back for the user who already accepted.
 */
class ConsentWithInteractiveFlowIT extends AbstractSympauthyContainerIT {

    private static final String CLIENT_ID = "third-party-app";
    private static final String EMAIL = "ada@example.com";
    private static final String PASSWORD = "Str0ngP@ssw0rd!";

    /** Password auth with an email identifier, plus the third-party client the test owns. */
    private static Map<String, Object> config(InteractiveFlowRegistry registry) {
        return Map.of(
                "auth", Map.of(
                        "by-password", Map.of("enabled", true),
                        "identifier-claims", List.of("email")),
                "claims", Map.of("email", Map.of("enabled", true)),
                "clients", Map.of(registry.clientId(), client(registry)));
    }

    private static Map<String, Object> client(InteractiveFlowRegistry registry) {
        Map<String, Object> client = registryClient(registry);
        client.put("kind", "third-party");
        client.put("allowed-scopes", List.of("openid", "email"));
        return client;
    }

    @Test
    void acceptsAndDeclinesTheConsentPage() {
        try (InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient(CLIENT_ID))
                        .withScopes("openid", "email");
                SympauthyContainer sympauthy = newContainer()
                        .withConfig(config(registry))
                        .withFlows(registry)) {
            AtomicReference<ConsentFlowResource> consentStep = new AtomicReference<>();
            InteractiveFlow signUp = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", EMAIL, "password", PASSWORD))
                    .withConsentHandler(resource -> {
                        consentStep.set(resource);
                        return ConsentDecision.ACCEPT;
                    });
            InteractiveFlow declined = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of(EMAIL, PASSWORD))
                    .withAuthorizationParam("prompt", "consent")
                    .withConsentHandler(resource -> ConsentDecision.DECLINE);
            try {
                sympauthy.start();

                // 1. Accept: the scopes the page listed, sent back, take the run on to a code.
                TokenResponse tokens = signUp.run().exchange();
                assertNotNull(tokens.accessToken());
                assertTrue(signUp.stepTypes().contains(FlowStep.Type.CONSENT), signUp.stepTypes().toString());
                assertFalse(consentStep.get().scopes().isEmpty(), "the page should list what it asks consent to");
                assertEquals(CLIENT_ID, consentStep.get().client().id());
                assertNotNull(consentStep.get().cancelUrl(), "the consent step should offer a way out");

                // 2. Decline: the browser leaves through cancel_url, back to the client without a code.
                FlowException failure = assertThrows(FlowException.class, declined::run);
                assertTrue(failure.getMessage().contains("instead of a code"), failure.getMessage());
                assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.CONSENT, FlowStep.Type.CANCEL),
                        declined.stepTypes());
            } catch (Throwable failure) {
                dumpLogs(sympauthy);
                throw failure;
            }
        }
    }
}
