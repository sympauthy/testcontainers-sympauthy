package com.sympauthy.testcontainers.flow;

import com.sympauthy.testcontainers.Client;
import com.sympauthy.testcontainers.client.TokenResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drives the mock flow frontend against a stub SympAuthy (the in-JVM {@link TestFlowServer}) — no
 * Docker. The stub plays SympAuthy's role: its {@code /authorize} redirects the browser to the
 * frontend's page URLs, and its Flow API returns the {@code redirect_url}s that move the browser from
 * page to page. This exercises the real mechanism: SympAuthy orchestrates, the frontend renders pages.
 */
class InteractiveFlowTest {

    private static final String FLOW_STATE = "flow-state-jwt";
    private static final String CODE = "auth-code-123";
    /** RFC 6238 Appendix B ASCII seed, Base32-encoded — a stub TOTP enrollment secret. */
    private static final String SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";
    /** A password {@code identifier_claims} entry in the post-#283 full-object shape. */
    private static final String IDENTIFIER_CLAIM =
            "{\"id\":\"email\",\"required\":true,\"name\":\"Email\",\"type\":\"string\",\"group\":null}";
    /** The session's context of a flow a client started: it names the client the steps no longer carry. */
    private static final String CLIENT_CONTEXT =
            "{\"client\":{\"id\":\"test-app\",\"display_name\":\"Test App\"},\"ui_locales\":[\"fr\",\"en\"]}";
    /** The session's context of a flow an administrator started: it names no client. */
    private static final String ADMINISTRATOR_CONTEXT = "{}";

    @Test
    void drivesSignUpToACodeAndTokens() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            assertEquals(CODE, result.code());
            assertEquals(List.of(FlowStep.Type.SIGN_UP, FlowStep.Type.COMPLETED), flow.stepTypes());

            // State transport across the mock frontend's server-side Flow API calls.
            assertEquals(FLOW_STATE, sympauthy.firstRequest("GET", "/api/v1/flow/sign-up").stateQueryParam());
            assertEquals("State " + FLOW_STATE,
                    sympauthy.firstRequest("POST", "/api/v1/flow/sign-up").headers().get("Authorization"));

            TokenResponse tokens = result.exchange();
            assertEquals("at", tokens.accessToken());
            String tokenBody = sympauthy.firstRequest("POST", "/api/oauth2/token").body();
            assertTrue(tokenBody.contains("grant_type=authorization_code"));
            assertTrue(tokenBody.contains("code=" + CODE));
            assertTrue(tokenBody.contains("code_verifier="));
            // A public client sends no secret — PKCE only.
            assertFalse(tokenBody.contains("client_secret="), tokenBody);
        }
    }

    @Test
    void sendsTheClientSecretAtExchangeForAConfidentialClient() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry
                        .forClient(Client.confidentialClient("test-app", "s3cr3t")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            flow.run().exchange();

            // A confidential client sends its secret as a client_secret_post form parameter by default.
            String tokenBody = sympauthy.firstRequest("POST", "/api/oauth2/token").body();
            assertTrue(tokenBody.contains("client_secret=s3cr3t"), tokenBody);
        }
    }

    @Test
    void sendsTheClientSecretViaBasicAuthWhenConfigured() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry
                        .forClient(Client.confidentialClient("test-app", "s3cr3t", Client.ClientAuthMethod.BASIC))
                        .withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            flow.run().exchange();

            // Basic auth: the secret rides the Authorization header, not the form body.
            TestFlowServer.RecordedRequest token = sympauthy.firstRequest("POST", "/api/oauth2/token");
            String expected = "Basic " + Base64.getEncoder()
                    .encodeToString("test-app:s3cr3t".getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, token.headers().get("Authorization"));
            assertFalse(token.body().contains("client_secret="), token.body());
        }
    }

    @Test
    void exposesTheVerifierOfTheChallengeSentOnAuthorize() throws Exception {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            // The verifier is the one behind the S256 challenge the authorize request carried, so a test
            // can present the code in a token request it builds itself.
            TestFlowServer.RecordedRequest authorize = sympauthy.firstRequest("GET", "/api/oauth2/authorize");
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(result.codeVerifier().getBytes(StandardCharsets.US_ASCII));
            assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(digest),
                    TestFlowServer.RecordedRequest.queryParam(authorize.query(), "code_challenge"));

            // exchange() still sends that same verifier.
            result.exchange();
            TestFlowServer.RecordedRequest token = sympauthy.firstRequest("POST", "/api/oauth2/token");
            assertEquals(result.codeVerifier(),
                    TestFlowServer.RecordedRequest.queryParam(token.body(), "code_verifier"));
        }
    }

    @Test
    void drivesCollectClaimsPage() {
        // Also exercises StepListener: it observes every step as it happens (with its data) and stays
        // in sync with the flow's own stepTypes() history.
        List<FlowStep> observed = new ArrayList<>();
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"))
                    .withClaimsHandler(claims -> Map.of("given_name", "Ada"))
                    .withStepListener(observed::add);

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/collect-claims?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/claims", request -> TestFlowServer.Response.json(200,
                    "{\"claims\":[{\"id\":\"given_name\",\"required\":true,\"name\":\"Given name\",\"type\":\"string\"}]}"));
            sympauthy.route("POST", "/api/v1/flow/claims", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            assertEquals(CODE, result.code());
            assertEquals(List.of(FlowStep.Type.SIGN_UP, FlowStep.Type.CLAIMS, FlowStep.Type.COMPLETED), flow.stepTypes());
            // The listener sees the same sequence and can read each step's raw data.
            assertEquals(flow.stepTypes(), observed.stream().map(FlowStep::type).toList());
            assertTrue(observed.stream().anyMatch(step ->
                    step.type() == FlowStep.Type.CLAIMS && step.data().containsKey("claims")));
            assertTrue(sympauthy.firstRequest("POST", "/api/v1/flow/claims").body().contains("given_name"));
        }
    }

    @Test
    void sendsTheInvitationTokenOnAuthorize() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("admin-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withInvitationToken("boot-tok-123")
                    .withSignUpHandler(configuration -> Map.of("email", "admin@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            assertEquals(CODE, result.code());
            // The invitation token redeems the invitation by riding the authorize request as a query param.
            TestFlowServer.RecordedRequest authorize = sympauthy.firstRequest("GET", "/api/oauth2/authorize");
            assertEquals("boot-tok-123",
                    TestFlowServer.RecordedRequest.queryParam(authorize.query(), "invitation_token"));
        }
    }

    @Test
    void sendsTheNonceOnAuthorize() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withNonce("n-0S6_WzA2Mj")
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            assertEquals(CODE, result.code());
            // The nonce rides the authorize request as a query param, to be echoed in the id_token.
            TestFlowServer.RecordedRequest authorize = sympauthy.firstRequest("GET", "/api/oauth2/authorize");
            assertEquals("n-0S6_WzA2Mj",
                    TestFlowServer.RecordedRequest.queryParam(authorize.query(), "nonce"));
        }
    }

    @Test
    void sendsArbitraryAuthorizationParamsOnAuthorize() {
        // The escape hatch for /authorize parameters the module does not model — here the OpenID Connect
        // Core §5.5 claims request, whose JSON value needs url-encoding to survive the query string.
        String claims = "{\"id_token\":{\"loyalty_tier\":null},\"userinfo\":{\"email\":{\"essential\":true}}}";
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withAuthorizationParam("claims", claims)
                    .withAuthorizationParam("prompt", "login consent")
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            // Both extras ride the authorize request and arrive intact: a JSON object and a
            // space-separated list, encoded on the wire and decoded back to what was set.
            TestFlowServer.RecordedRequest authorize = sympauthy.firstRequest("GET", "/api/oauth2/authorize");
            assertEquals(claims, TestFlowServer.RecordedRequest.queryParam(authorize.query(), "claims"));
            assertEquals("login consent",
                    TestFlowServer.RecordedRequest.queryParam(authorize.query(), "prompt"));
            assertFalse(authorize.query().contains(claims), authorize.query());

            // The run stays an ordinary run(): the driver kept the PKCE pair, so the result exchanges.
            assertEquals(CODE, result.code());
            assertEquals("at", result.exchange().accessToken());
            assertTrue(sympauthy.firstRequest("POST", "/api/oauth2/token").body().contains("code_verifier="));
        }
    }

    @Test
    void sendsOnlyTheDriverComputedParamsOnAuthorizeByDefault() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            flow.run();

            // With no withAuthorizationParam call the authorize request is exactly what it always was.
            TestFlowServer.RecordedRequest authorize = sympauthy.firstRequest("GET", "/api/oauth2/authorize");
            assertEquals(List.of("response_type", "client_id", "redirect_uri", "scope", "state",
                    "code_challenge", "code_challenge_method"), paramNames(authorize.query()));
        }
    }

    @Test
    void refusesAuthorizationParamsTheDriverComputes() {
        try (InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow();

            // Tampering with one of these would produce a request run() could not exchange afterwards, so
            // it is refused — naming the parameter — rather than silently honoured.
            for (String computed : List.of("response_type", "client_id", "redirect_uri", "scope", "state",
                    "code_challenge", "code_challenge_method")) {
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> flow.withAuthorizationParam(computed, "tampered"));
                assertTrue(failure.getMessage().contains(computed), failure.getMessage());
            }
            assertThrows(IllegalArgumentException.class, () -> flow.withAuthorizationParam(" ", "x"));
            assertThrows(IllegalArgumentException.class, () -> flow.withAuthorizationParam("prompt", null));
        }
    }

    @Test
    void abortsWhenSympAuthyRedirectsToTheErrorPage() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(configuration -> Map.of("email", "ada@example.com", "password", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-up", request ->
                    TestFlowServer.Response.json(200, redirectTo(registry.frontendUrl() + "/error?error=nope")));
            attach(registry, sympauthy);

            assertThrows(FlowException.class, flow::run);
        }
    }

    @Test
    void failsWhenSympAuthyRedirectsToAnUnsupportedPage() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow();

            registerSympAuthy(sympauthy, registry);
            // The authorization server sends the browser to a flow page the mock frontend does not serve.
            sympauthy.route("GET", "/api/oauth2/authorize", request ->
                    TestFlowServer.Response.seeOther(registry.frontendUrl() + "/mfa?state=" + FLOW_STATE));
            attach(registry, sympauthy);

            UnsupportedFlowStepException failure = assertThrows(UnsupportedFlowStepException.class, flow::run);
            assertTrue(failure.getMessage().contains("/mfa"), failure.getMessage());
        }
    }

    @Test
    void failsWhenNoAuthenticationHandlerIsConfigured() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow();

            registerSympAuthy(sympauthy, registry);
            attach(registry, sympauthy);

            assertThrows(FlowException.class, flow::run);
        }
    }

    @Test
    void failsWhenNotAttachedToAContainer() {
        try (InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow().withSignUpHandler(configuration -> Map.of());
            assertThrows(IllegalStateException.class, flow::run);
        }
    }

    @Test
    void drivesConfirmApproveThroughTotpEnrollmentToSuccess() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            String startUrl = registry.frontendUrl() + "/confirm?state=" + FLOW_STATE;

            AtomicReference<ConfirmFlowResource> seen = new AtomicReference<>();
            AtomicReference<TotpEnrollData> enrolled = new AtomicReference<>();
            AtomicReference<String> submittedCode = new AtomicReference<>();
            InteractiveFlow flow = registry.newFlow()
                    .withConfirmHandler(resource -> {
                        seen.set(resource);
                        return ConfirmDecision.CONFIRM;
                    })
                    .withTotpEnrollmentHandler(data -> {
                        enrolled.set(data);
                        String code = Totp.code(data.secret());
                        submittedCode.set(code);
                        return code;
                    })
                    .driveFrom(startUrl, returnUrl);

            // The server-orchestrated enrollment: confirm → mfa selection (auto) → totp enroll → return.
            routeContext(sympauthy, CLIENT_CONTEXT);
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\",\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            sympauthy.route("POST", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/mfa-selection-for-enrollment?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/mfa/enrollment", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/mfa-totp-enroll?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/mfa/totp/enroll", request -> TestFlowServer.Response.json(200,
                    "{\"uri\":\"otpauth://totp/x?secret=" + SECRET + "\",\"secret\":\"" + SECRET + "\"}"));
            sympauthy.route("POST", "/api/v1/flow/mfa/totp/enroll", request ->
                    TestFlowServer.Response.json(200, redirectTo(returnUrl + "?sympauthy_flow=mfa_enrollment")));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertTrue(result.isSuccess());
            assertEquals(FlowOutcome.SUCCESS, result.outcome());
            assertEquals("mfa_enrollment", result.terminalParam("sympauthy_flow"));
            assertEquals(List.of(FlowStep.Type.CONFIRM, FlowStep.Type.MFA), flow.stepTypes());
            assertEquals("enroll_mfa", seen.get().action());
            // Both steps name the client from the session's context, read once for the run.
            assertEquals(new ClientReference("test-app", "Test App"), seen.get().client());
            assertEquals(new ClientReference("test-app", "Test App"), enrolled.get().client());
            List<TestFlowServer.RecordedRequest> contextReads = sympauthy.requests("GET", "/api/v1/flow/context");
            assertEquals(1, contextReads.size());
            assertEquals(FLOW_STATE, contextReads.get(0).stateQueryParam());
            // State transport: GET carries ?state=, the bodyless confirm POST carries Authorization: State.
            assertEquals(FLOW_STATE, sympauthy.firstRequest("GET", "/api/v1/flow/confirm").stateQueryParam());
            TestFlowServer.RecordedRequest confirmPost = sympauthy.firstRequest("POST", "/api/v1/flow/confirm");
            assertEquals("State " + FLOW_STATE, confirmPost.headers().get("Authorization"));
            assertEquals("", confirmPost.body());
            // The code generated from the enrollment secret was submitted to the enroll endpoint.
            assertTrue(sympauthy.firstRequest("POST", "/api/v1/flow/mfa/totp/enroll").body()
                    .contains("\"code\":\"" + submittedCode.get() + "\""), submittedCode.get());
        }
    }

    @Test
    void declinesAConfirmThroughItsCancelUrlToACanceledReturn() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            String startUrl = registry.frontendUrl() + "/confirm?state=" + FLOW_STATE;

            AtomicReference<ConfirmFlowResource> seen = new AtomicReference<>();
            InteractiveFlow flow = registry.newFlow()
                    .withConfirmHandler(resource -> {
                        seen.set(resource);
                        return ConfirmDecision.CANCEL;
                    })
                    .driveFrom(startUrl, returnUrl);

            routeContext(sympauthy, ADMINISTRATOR_CONTEXT);
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\",\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            // Leaving is a GET the browser makes; the server answers it with a 303 to the one return URL.
            sympauthy.route("GET", "/api/v1/flow/cancel", request -> TestFlowServer.Response.seeOther(returnUrl
                    + "?sympauthy_flow=mfa_enrollment&sympauthy_flow_error=auth.interactive_flow_session.cancelled"));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertTrue(result.isCanceled());
            assertEquals(FlowOutcome.CANCELED, result.outcome());
            assertEquals(List.of(FlowStep.Type.CONFIRM, FlowStep.Type.CANCEL), flow.stepTypes());
            assertEquals("auth.interactive_flow_session.cancelled", result.terminalParam("sympauthy_flow_error"));
            assertEquals(cancelUrl(sympauthy), seen.get().cancelUrl());
            // A context naming no client: an administrator started the flow.
            assertNull(seen.get().client());
            // The browser followed the step's cancel_url as given, state included.
            assertEquals(FLOW_STATE, sympauthy.firstRequest("GET", "/api/v1/flow/cancel").stateQueryParam());
        }
    }

    @Test
    void reportsAReturnWithAnyOtherFlowErrorAsFailed() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            InteractiveFlow flow = registry.newFlow()
                    .withConfirmHandler(resource -> ConfirmDecision.CONFIRM)
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE, returnUrl);

            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(returnUrl + "?sympauthy_flow=mfa_enrollment"
                            + "&sympauthy_flow_error=auth.interactive_flow_session.expired")));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertTrue(result.isFailed());
            assertEquals(FlowOutcome.FAILED, result.outcome());
            assertEquals("auth.interactive_flow_session.expired", result.terminalParam("sympauthy_flow_error"));
        }
    }

    @Test
    void exposesTheReturnStateTheReturnEchoes() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            InteractiveFlow flow = registry.newFlow()
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE, returnUrl);

            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(returnUrl + "?sympauthy_flow=mfa_enrollment&sympauthy_return_state=xyz")));
            attach(registry, sympauthy);

            assertEquals("xyz", flow.drive().returnState());
            assertNull(new FlowResult(FlowOutcome.SUCCESS, returnUrl, Map.of(), List.of()).returnState());
        }
    }

    @Test
    void failsAReturnThatDoesNotNameTheFlow() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            InteractiveFlow flow = registry.newFlow()
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE, returnUrl);

            // No sympauthy_flow: the return path was reached, but not through SympAuthy's hand-back.
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(returnUrl)));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::drive);
            assertTrue(failure.getMessage().contains("without sympauthy_flow"), failure.getMessage());
        }
    }

    @Test
    void readsAnAuthorizationPickedUpFromAPageFromItsCode() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .driveFrom(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE, registry.redirectUri());

            registerSympAuthy(sympauthy, registry);
            // An authorization's redirect carries the code and the client's state, and no return parameter.
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.redirectUri() + "?code=" + CODE + "&state=client-state")));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertEquals(FlowOutcome.SUCCESS, result.outcome());
            assertEquals(CODE, result.terminalParam("code"));
            assertEquals("client-state", result.terminalParam("state"));
            assertNull(result.returnState());
            assertEquals(List.of(FlowStep.Type.SIGN_IN), result.stepTypes());
        }
    }

    @Test
    void readsAnAuthorizationLeftThroughItsCancelUrlAsCanceled() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withConsentHandler(resource -> ConsentDecision.DECLINE)
                    .driveFrom(registry.frontendUrl() + "/consent?state=" + FLOW_STATE, registry.redirectUri());

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\"],\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            sympauthy.route("GET", "/api/v1/flow/cancel", request -> TestFlowServer.Response.seeOther(
                    registry.redirectUri() + "?error=access_denied&state=client-state"));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertEquals(FlowOutcome.CANCELED, result.outcome());
            assertEquals("access_denied", result.terminalParam("error"));
            assertEquals(List.of(FlowStep.Type.CONSENT, FlowStep.Type.CANCEL), result.stepTypes());
        }
    }

    @Test
    void readsAnAuthorizationRedirectedWithAnyOtherErrorAsFailed() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .driveFrom(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE, registry.redirectUri());

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.redirectUri() + "?error=server_error&state=client-state")));
            attach(registry, sympauthy);

            FlowResult result = flow.drive();

            assertEquals(FlowOutcome.FAILED, result.outcome());
            assertEquals("server_error", result.terminalParam("error"));
        }
    }

    @Test
    void failsAnAuthorizationRedirectCarryingNeitherACodeNorAnError() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .driveFrom(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE, registry.redirectUri());

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.redirectUri() + "?state=client-state")));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::drive);
            assertTrue(failure.getMessage().contains("neither a code nor an error"), failure.getMessage());
        }
    }

    @Test
    void readsAnAuthorizationRedirectCarryingAnErrorBesideACodeByItsError() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .driveFrom(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE, registry.redirectUri());

            registerSympAuthy(sympauthy, registry);
            // OAuth2 never sends both; the error wins, as it does for run().
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.redirectUri() + "?code=" + CODE + "&error=server_error")));
            attach(registry, sympauthy);

            assertEquals(FlowOutcome.FAILED, flow.drive().outcome());
        }
    }

    @Test
    void failsAReturnDestinationRunThatLandsOnTheClientCallback() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            String returnUrl = registry.frontendUrl() + "/mfa-return";
            InteractiveFlow flow = registry.newFlow()
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE, returnUrl);

            // The callback is not the return URL this run waits on, so a code landing there is no success.
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.redirectUri() + "?code=" + CODE)));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::drive);
            assertTrue(failure.getMessage().contains("did not reach the return URL"), failure.getMessage());
        }
    }

    @Test
    void failsToDeclineAConfirmThatOffersNoCancelUrl() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withConfirmHandler(resource -> ConfirmDecision.CANCEL)
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE,
                            registry.frontendUrl() + "/mfa-return");

            routeContext(sympauthy, ADMINISTRATOR_CONTEXT);
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\"}"));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::drive);
            assertTrue(failure.getMessage().contains("no cancel_url"), failure.getMessage());
        }
    }

    @Test
    void failsARunWhoseAuthorizationIsDeclinedAtAConfirm() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConfirmHandler(resource -> ConfirmDecision.CANCEL);

            registerSympAuthy(sympauthy, registry);
            // Five redirects in all (authorize, sign-in, collect-claims, confirm, cancel): more than the JDK
            // client follows on its own, so the browser has to follow them itself.
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/collect-claims?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/claims", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\",\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            // An authorization answers a person leaving through OAuth2: the client's redirect URI, with
            // access_denied and the client's state, never a code.
            sympauthy.route("GET", "/api/v1/flow/cancel", request -> TestFlowServer.Response.seeOther(
                    registry.redirectUri() + "?error=access_denied&state="
                            + sympauthy.firstRequest("GET", "/api/oauth2/authorize").stateQueryParam()));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::run);

            String clientState = sympauthy.firstRequest("GET", "/api/oauth2/authorize").stateQueryParam();
            assertTrue(failure.getMessage().contains("error=access_denied"), failure.getMessage());
            assertTrue(failure.getMessage().contains("state=" + clientState), failure.getMessage());
            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.CONFIRM, FlowStep.Type.CANCEL),
                    flow.stepTypes());
        }
    }

    @Test
    void acceptsAConsentBySendingBackTheScopesThePageListed() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile", "email")) {
            AtomicReference<ConsentFlowResource> consent = new AtomicReference<>();
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConsentHandler(resource -> {
                        consent.set(resource);
                        return ConsentDecision.ACCEPT;
                    });

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            // Not the scopes the authorization requested: the page lists only those waiting for consent.
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\",\"email\"],\"cancel_url\":\"" + cancelUrl(sympauthy) + "\","
                            + "\"back_url\":\"" + registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE + "\"}"));
            sympauthy.route("POST", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            assertEquals(CODE, flow.run().code());

            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.CONSENT, FlowStep.Type.COMPLETED),
                    flow.stepTypes());
            assertEquals(List.of("profile", "email"), consent.get().scopes());
            assertEquals(new ClientReference("test-app", "Test App"), consent.get().client());
            assertEquals(cancelUrl(sympauthy), consent.get().cancelUrl());
            assertEquals(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE, consent.get().backUrl());

            assertEquals(FLOW_STATE, sympauthy.firstRequest("GET", "/api/v1/flow/consent").stateQueryParam());
            TestFlowServer.RecordedRequest accept = sympauthy.firstRequest("POST", "/api/v1/flow/consent");
            assertEquals("State " + FLOW_STATE, accept.headers().get("Authorization"));
            assertEquals("{\"scopes\":[\"profile\",\"email\"]}", accept.body());
        }
    }

    @Test
    void continuesPastAConsentPageThatNothingWaitsOn() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            // No handler is needed where the page asks nothing.
            assertEquals(CODE, flow.run().code());
            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.COMPLETED), flow.stepTypes());
            assertTrue(sympauthy.requests("POST", "/api/v1/flow/consent").isEmpty());
        }
    }

    @Test
    void failsARunWhoseAuthorizationIsDeclinedAtAConsent() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConsentHandler(resource -> ConsentDecision.DECLINE);

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\"],\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            sympauthy.route("GET", "/api/v1/flow/cancel", request -> TestFlowServer.Response.seeOther(
                    registry.redirectUri() + "?error=access_denied&state="
                            + sympauthy.firstRequest("GET", "/api/oauth2/authorize").stateQueryParam()));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::run);

            assertTrue(failure.getMessage().contains("error=access_denied"), failure.getMessage());
            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.CONSENT, FlowStep.Type.CANCEL),
                    flow.stepTypes());
            assertTrue(sympauthy.requests("POST", "/api/v1/flow/consent").isEmpty());
        }
    }

    @Test
    void failsToDeclineAConsentThatOffersNoCancelUrl() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConsentHandler(resource -> ConsentDecision.DECLINE);

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\"]}"));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::run);
            assertTrue(failure.getMessage().contains("no cancel_url"), failure.getMessage());
        }
    }

    @Test
    void failsARunWhoseConsentPageTheServerRefuses() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConsentHandler(resource -> ConsentDecision.ACCEPT);

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(401,
                    "{\"error_code\":\"flow.state.invalid\"}"));
            attach(registry, sympauthy);

            // A refusal is not a page listing no scopes: the run fails naming it, and no step is recorded.
            FlowException failure = assertThrows(FlowException.class, flow::run);
            assertTrue(failure.getMessage().contains("consent page (HTTP 401)"), failure.getMessage());
            assertTrue(failure.getMessage().contains("flow.state.invalid"), failure.getMessage());
            assertEquals(List.of(FlowStep.Type.SIGN_IN), flow.stepTypes());
            assertTrue(sympauthy.requests("POST", "/api/v1/flow/consent").isEmpty());
        }
    }

    @Test
    void failsARunWhoseConsentHandlerReturnsNoDecision() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withConsentHandler(resource -> null);

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/consent?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\"],\"cancel_url\":\"" + cancelUrl(sympauthy) + "\"}"));
            attach(registry, sympauthy);

            // No decision is neither answer: nothing is accepted, and the flow is not left either.
            FlowException failure = assertThrows(FlowException.class, flow::run);
            assertTrue(failure.getMessage().contains("consent handler returned no decision"), failure.getMessage());
            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.CONSENT), flow.stepTypes());
            assertTrue(sympauthy.requests("POST", "/api/v1/flow/consent").isEmpty());
            assertTrue(sympauthy.requests("GET", "/api/v1/flow/cancel").isEmpty());
        }
    }

    @Test
    void reportsAConsentWithoutAHandlerBeforeReadingTheSessionsContext() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid", "profile")) {
            InteractiveFlow flow = registry.newFlow();

            registerSympAuthy(sympauthy, registry);
            // A session the person already signed in to: authorize goes straight to the consent page.
            sympauthy.route("GET", "/api/oauth2/authorize", request ->
                    TestFlowServer.Response.seeOther(registry.frontendUrl() + "/consent?state=" + FLOW_STATE));
            sympauthy.route("GET", "/api/v1/flow/context", request -> TestFlowServer.Response.json(401,
                    "{\"error_code\":\"flow.state.invalid\"}"));
            sympauthy.route("GET", "/api/v1/flow/consent", request -> TestFlowServer.Response.json(200,
                    "{\"scopes\":[\"profile\"]}"));
            attach(registry, sympauthy);

            // No default answer: a page asking the person a decision fails the run without its handler.
            UnsupportedFlowStepException failure = assertThrows(UnsupportedFlowStepException.class, flow::run);
            assertTrue(failure.getMessage().contains("scopes [profile]) but no withConsentHandler"),
                    failure.getMessage());
            assertEquals(List.of(FlowStep.Type.CONSENT), flow.stepTypes());
            assertTrue(sympauthy.requests("GET", "/api/v1/flow/context").isEmpty());
            assertTrue(sympauthy.requests("POST", "/api/v1/flow/consent").isEmpty());
        }
    }

    @Test
    void readsTheClientOfEveryStepOfARunFromOneReadOfTheSessionsContext() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            AtomicReference<SignInFlowResource> signIn = new AtomicReference<>();
            AtomicReference<ConfirmFlowResource> confirm = new AtomicReference<>();
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(resource -> {
                        signIn.set(resource);
                        return Credentials.of("ada@example.com", "s3cret");
                    })
                    .withConfirmHandler(resource -> {
                        confirm.set(resource);
                        return ConfirmDecision.CONFIRM;
                    });

            registerSympAuthy(sympauthy, registry);
            // A client on a step's own body is no longer what the server sends; the driver ignores it.
            sympauthy.route("GET", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    "{\"password\":{\"identifier_claims\":[" + IDENTIFIER_CLAIM + "]},\"providers\":[],"
                            + "\"client\":{\"id\":\"stale\"}}"));
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE)));
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\"}"));
            sympauthy.route("POST", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            assertEquals(CODE, flow.run().code());

            assertEquals(new ClientReference("test-app", "Test App"), signIn.get().client());
            assertEquals(new ClientReference("test-app", "Test App"), confirm.get().client());
            List<TestFlowServer.RecordedRequest> contextReads = sympauthy.requests("GET", "/api/v1/flow/context");
            assertEquals(1, contextReads.size());
            assertEquals(FLOW_STATE, contextReads.get(0).stateQueryParam());
        }
    }

    @Test
    void failsARunWhoseSessionContextCannotBeRead() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(resource -> Credentials.of("ada@example.com", "s3cret"));

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("GET", "/api/v1/flow/context", request -> TestFlowServer.Response.json(401,
                    "{\"error_code\":\"flow.state.invalid\"}"));
            attach(registry, sympauthy);

            // Not a null client() a handler would take for an administrator-started flow.
            FlowException failure = assertThrows(FlowException.class, flow::run);
            assertTrue(failure.getMessage().contains("context (HTTP 401)"), failure.getMessage());
        }
    }

    @Test
    void readsTheSessionsContextAfreshForEachRunOfARegistry() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            AtomicReference<String> context = new AtomicReference<>(CLIENT_CONTEXT);
            List<ClientReference> clients = new ArrayList<>();
            SignInHandler signIn = resource -> {
                clients.add(resource.client());
                return Credentials.of("ada@example.com", "s3cret");
            };

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("GET", "/api/v1/flow/context", request -> TestFlowServer.Response.json(200, context.get()));
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            registry.newFlow().withSignInHandler(signIn).run();
            context.set(ADMINISTRATOR_CONTEXT);
            registry.newFlow().withSignInHandler(signIn).run();

            // The second run does not inherit the first run's client.
            assertEquals(Arrays.asList(new ClientReference("test-app", "Test App"), null), clients);
            assertEquals(2, sympauthy.requests("GET", "/api/v1/flow/context").size());
        }
    }

    @Test
    void readsTheClientOfTheSignUpStepFromTheContextAndANullDisplayNameWhereItGivesNone() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            AtomicReference<SignUpFlowResource> signUp = new AtomicReference<>();
            InteractiveFlow flow = registry.newFlow()
                    .withSignUpHandler(resource -> {
                        signUp.set(resource);
                        return Map.of("email", "ada@example.com", "password", "s3cret");
                    });

            registerSympAuthy(sympauthy, registry);
            routeContext(sympauthy, "{\"client\":{\"id\":\"test-app\"}}");
            sympauthy.route("POST", "/api/v1/flow/sign-up", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            flow.run();

            assertEquals(new ClientReference("test-app", null), signUp.get().client());
        }
    }

    @Test
    void reportsAConfirmWithoutAHandlerBeforeReadingTheSessionsContext() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .driveFrom(registry.frontendUrl() + "/confirm?state=" + FLOW_STATE,
                            registry.frontendUrl() + "/mfa-return");

            sympauthy.route("GET", "/api/v1/flow/context", request -> TestFlowServer.Response.json(401,
                    "{\"error_code\":\"flow.state.invalid\"}"));
            sympauthy.route("GET", "/api/v1/flow/confirm", request -> TestFlowServer.Response.json(200,
                    "{\"action\":\"enroll_mfa\"}"));
            attach(registry, sympauthy);

            FlowException failure = assertThrows(FlowException.class, flow::drive);
            assertTrue(failure.getMessage().contains("action enroll_mfa) but no withConfirmHandler"),
                    failure.getMessage());
            assertEquals(List.of(FlowStep.Type.CONFIRM), flow.stepTypes());
            assertTrue(sympauthy.requests("GET", "/api/v1/flow/context").isEmpty());
        }
    }

    @Test
    void parsesTheSessionsContext() {
        SessionContext context = SessionContext.fromMap(Map.of(
                "client", Map.of("id", "test-app", "display_name", "Test App"),
                "ui_locales", List.of("fr", "en")));

        assertEquals(new ClientReference("test-app", "Test App"), context.client());
        assertEquals(List.of("fr", "en"), context.uiLocales());
        assertEquals(new SessionContext(null, List.of()), SessionContext.fromMap(Map.of()));
    }

    @Test
    void exposesTheCancelUrlOfEveryModelledStepAndNullWhereTheServerSentNone() {
        Map<String, Object> withCancel = Map.of("cancel_url", "http://sympauthy/api/v1/flow/cancel?state=s");
        SessionContext context = new SessionContext(null, List.of());

        assertEquals("http://sympauthy/api/v1/flow/cancel?state=s", SignInFlowResource.fromMap(withCancel, context).cancelUrl());
        assertEquals("http://sympauthy/api/v1/flow/cancel?state=s", SignUpFlowResource.fromMap(withCancel, context).cancelUrl());
        assertEquals("http://sympauthy/api/v1/flow/cancel?state=s", ConfirmFlowResource.fromMap(withCancel, context).cancelUrl());
        assertEquals("http://sympauthy/api/v1/flow/cancel?state=s", TotpEnrollData.fromMap(withCancel, context).cancelUrl());
        assertEquals("http://sympauthy/api/v1/flow/cancel?state=s", ConsentFlowResource.fromMap(withCancel, context).cancelUrl());

        assertNull(SignInFlowResource.fromMap(Map.of(), context).cancelUrl());
        assertNull(SignUpFlowResource.fromMap(Map.of(), context).cancelUrl());
        assertNull(ConfirmFlowResource.fromMap(Map.of(), context).cancelUrl());
        assertNull(TotpEnrollData.fromMap(Map.of(), context).cancelUrl());
        assertNull(ConsentFlowResource.fromMap(Map.of(), context).cancelUrl());
    }

    @Test
    void picksTheTotpMethodWhenTheMfaChallengeListsMethodsWithoutAnAutoRedirect() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> Credentials.of("ada@example.com", "s3cret"))
                    .withTotpChallengeHandler(() -> "123456");

            registerSympAuthy(sympauthy, registry);
            sympauthy.route("POST", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/mfa-selection-for-challenge?state=" + FLOW_STATE)));
            // Neither redirect_url nor skip_redirect_url: the driver has to pick a method from the list.
            // A method it cannot drive comes first, so following the first entry would end on a page
            // this frontend does not serve.
            sympauthy.route("GET", "/api/v1/flow/mfa/challenge", request -> TestFlowServer.Response.json(200,
                    "{\"methods\":["
                            + "{\"method\":\"webauthn\",\"redirect_url\":\""
                            + registry.frontendUrl() + "/mfa-webauthn-challenge?state=" + FLOW_STATE + "\"},"
                            + "{\"method\":\"totp\",\"redirect_url\":\""
                            + registry.frontendUrl() + "/mfa-totp-challenge?state=" + FLOW_STATE + "\"}]}"));
            sympauthy.route("POST", "/api/v1/flow/mfa/totp", request -> TestFlowServer.Response.json(200,
                    redirectTo(registry.frontendUrl() + "/callback?state=oauth&code=" + CODE)));
            attach(registry, sympauthy);

            AuthorizationResult result = flow.run();

            assertEquals(CODE, result.code());
            assertEquals(List.of(FlowStep.Type.SIGN_IN, FlowStep.Type.MFA, FlowStep.Type.COMPLETED),
                    flow.stepTypes());
            assertTrue(sympauthy.firstRequest("POST", "/api/v1/flow/mfa/totp").body()
                    .contains("\"code\":\"123456\""));
        }
    }

    @Test
    void rethrowsAFailedAssertionFromAHandler() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app")).withScopes("openid")) {
            InteractiveFlow flow = registry.newFlow()
                    .withSignInHandler(configuration -> {
                        throw new AssertionError("sign-in offered the wrong claims");
                    });

            registerSympAuthy(sympauthy, registry);
            attach(registry, sympauthy);

            // The handler's own failure, not the transport error of a dropped connection.
            AssertionError failure = assertThrows(AssertionError.class, flow::run);
            assertEquals("sign-in offered the wrong claims", failure.getMessage());
        }
    }

    @Test
    void rejectsDriveUrlsOutsideTheFrontend() {
        try (TestFlowServer sympauthy = new TestFlowServer();
                InteractiveFlowRegistry registry = InteractiveFlowRegistry.forClient(Client.publicClient("test-app"))) {
            InteractiveFlow flow = registry.newFlow()
                    .withConfirmHandler(resource -> ConfirmDecision.CONFIRM)
                    .driveFrom(registry.frontendUrl() + "/confirm?state=x", "https://evil.example.com/return");
            attach(registry, sympauthy);

            assertThrows(IllegalArgumentException.class, flow::drive);
        }
    }

    /** The query parameter names of a recorded request, in the order they were sent. */
    private static List<String> paramNames(String query) {
        return Arrays.stream(query.split("&")).map(pair -> pair.substring(0, pair.indexOf('='))).toList();
    }

    private static void registerSympAuthy(TestFlowServer sympauthy, InteractiveFlowRegistry registry) {
        sympauthy.route("GET", "/.well-known/openid-configuration", request ->
                TestFlowServer.Response.json(200, discovery(sympauthy.baseUrl())));
        // /authorize sends the browser to the mock frontend's sign-in page with a state token.
        sympauthy.route("GET", "/api/oauth2/authorize", request ->
                TestFlowServer.Response.seeOther(registry.frontendUrl() + "/sign-in?state=" + FLOW_STATE));
        routeContext(sympauthy, CLIENT_CONTEXT);
        sympauthy.route("GET", "/api/v1/flow/sign-in", request -> TestFlowServer.Response.json(200,
                "{\"password\":{\"identifier_claims\":[" + IDENTIFIER_CLAIM + "]},\"providers\":[]}"));
        sympauthy.route("GET", "/api/v1/flow/sign-up", request -> TestFlowServer.Response.json(200,
                "{\"password\":{\"identifier_claims\":[" + IDENTIFIER_CLAIM + "]}}"));
        sympauthy.route("POST", "/api/oauth2/token", request -> TestFlowServer.Response.json(200,
                "{\"access_token\":\"at\",\"id_token\":\"it\",\"token_type\":\"Bearer\",\"expires_in\":3600}"));
    }

    private static void routeContext(TestFlowServer sympauthy, String context) {
        sympauthy.route("GET", "/api/v1/flow/context", request -> TestFlowServer.Response.json(200, context));
    }

    private static void attach(InteractiveFlowRegistry registry, TestFlowServer sympauthy) {
        registry.attach(sympauthy.baseUrl(), sympauthy.baseUrl() + "/.well-known/openid-configuration");
    }

    private static String discovery(String base) {
        return "{\"issuer\":\"" + base + "\","
                + "\"authorization_endpoint\":\"" + base + "/api/oauth2/authorize\","
                + "\"token_endpoint\":\"" + base + "/api/oauth2/token\"}";
    }

    /** The {@code cancel_url} the stub server hands a step: its leave endpoint, carrying the flow state. */
    private static String cancelUrl(TestFlowServer sympauthy) {
        return sympauthy.baseUrl() + "/api/v1/flow/cancel?state=" + FLOW_STATE;
    }

    private static String redirectTo(String url) {
        return "{\"redirect_url\":\"" + url + "\"}";
    }
}
