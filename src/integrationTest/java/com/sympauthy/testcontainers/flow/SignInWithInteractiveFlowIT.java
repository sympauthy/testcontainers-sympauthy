package com.sympauthy.testcontainers.flow;

import com.nimbusds.jwt.SignedJWT;
import com.sympauthy.testcontainers.AbstractSympauthyContainerIT;
import com.sympauthy.testcontainers.Client;
import com.sympauthy.testcontainers.SympauthyContainer;
import com.sympauthy.testcontainers.client.TokenResponse;
import org.junit.jupiter.api.Test;

import java.text.ParseException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Drives a real sign-in end to end. Sign-in cannot be tested in isolation — the user has to exist
 * first — so this registers two flows on one {@link InteractiveFlowRegistry} (sharing a single client
 * and flow definition): a sign-up that creates the user, then a sign-in as that same user. The proof
 * that sign-in genuinely authenticated the account is that both runs yield id_tokens with the
 * <em>same</em> subject.
 */
class SignInWithInteractiveFlowIT extends AbstractSympauthyContainerIT {

    private static final String CLIENT_ID = "test-app";
    private static final String CLIENT_NAME = "Test App";
    private static final String EMAIL = "ada@example.com";
    private static final String PASSWORD = "Str0ngP@ssw0rd!";

    /**
     * Password auth with an email identifier, plus the public client the test owns — wired to the
     * frontend's callback and flow id. Only the {@code flows.<id>} definition comes from {@code withFlows}.
     */
    private static Map<String, Object> config(InteractiveFlowRegistry registry) {
        return Map.of(
                "auth", Map.of(
                        "by-password", Map.of("enabled", true),
                        "identifier-claims", List.of("email")),
                "claims", Map.of("email", Map.of("enabled", true)),
                "clients", Map.of(registry.clientId(), Map.of(
                        "public", true,
                        "display-name", CLIENT_NAME,
                        "authorizationFlow", registry.flowId(),
                        "allowed-grant-types", List.of("authorization_code"),
                        "allowed-scopes", List.of("openid"),
                        // Pin the default scopes too: a client inherits them from
                        // templates.clients.default.default-scopes otherwise, and the server refuses a
                        // default scope that allowed-scopes does not allow (/authorize then 500s).
                        "default-scopes", List.of("openid"),
                        "allowed-redirect-uris", List.of(registry.redirectUri()))));
    }

    @Test
    void signsInAsAPreviouslySignedUpUser() throws Exception {
        try (InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient(CLIENT_ID))
                        .withScopes("openid");
                SympauthyContainer sympauthy = newContainer()
                        .withConfig(config(registry))
                        .withFlows(registry)) {
            AtomicReference<SignUpFlowResource> signUpStep = new AtomicReference<>();
            AtomicReference<SignInFlowResource> signInStep = new AtomicReference<>();
            InteractiveFlow signUp = registry.newFlow()
                    .withSignUpHandler(configuration -> {
                        signUpStep.set(configuration);
                        return Map.of("email", EMAIL, "password", PASSWORD);
                    });
            InteractiveFlow signIn = registry.newFlow()
                    .withSignInHandler(configuration -> {
                        signInStep.set(configuration);
                        return Credentials.of(EMAIL, PASSWORD);
                    });
            try {
                sympauthy.start();

                // 1. Sign up to create the user, and remember who was created.
                TokenResponse signUpTokens = signUp.run().exchange();
                String signUpSubject = subjectOf(signUpTokens);
                assertNotNull(signUpSubject, "sign-up id_token should identify a subject");
                assertEquals(List.of(FlowStep.Type.SIGN_UP, FlowStep.Type.COMPLETED), signUp.stepTypes());

                // 2. Sign in as that user, in a fresh browser session (no lingering sign-up cookie).
                TokenResponse signInTokens = signIn.run().exchange();
                String signInSubject = subjectOf(signInTokens);
                assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.COMPLETED), signIn.stepTypes());

                assertEquals(signUpSubject, signInSubject,
                        "sign-in should authenticate the user created at sign-up");

                // Each step names the client the session was started for, read from the session's context.
                assertEquals(new ClientReference(CLIENT_ID, CLIENT_NAME), signUpStep.get().client());
                assertEquals(new ClientReference(CLIENT_ID, CLIENT_NAME), signInStep.get().client());
            } catch (Throwable failure) {
                System.out.println("=== SYMPAUTHY CONTAINER LOGS ===");
                System.out.println(safeLogs(sympauthy));
                throw failure;
            }
        }
    }

    private static String subjectOf(TokenResponse tokens) throws ParseException {
        assertNotNull(tokens.idToken(), "the openid scope should yield an id_token");
        return SignedJWT.parse(tokens.idToken()).getJWTClaimsSet().getSubject();
    }

    private static String safeLogs(SympauthyContainer sympauthy) {
        try {
            return sympauthy.getLogs();
        } catch (RuntimeException e) {
            return "(logs unavailable: " + e + ")";
        }
    }
}
