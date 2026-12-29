# CLAUDE.md

Guidance for Claude Code (claude.ai/code) when working in this repository.

## What this is

A single-module Testcontainers module that runs [SympAuthy](https://sympauthy.github.io/) — a
self-hosted OAuth 2.1 / OpenID Connect authorization server — from Java tests. Consumers add it as a
library dependency and drive `SympauthyContainer` from their own test suites.

**Usage is documented for users** at <https://sympauthy.github.io/testcontainers/> (per-topic links in
the README): getting started, configuration, interactive flow, clients, MFA, invitations, Admin API,
server-initiated flows. This file covers only what neither that site nor the code states: layout,
commands, and the invariants to preserve when editing.

### Source layout (`src/main/java`)

```
com.sympauthy.testcontainers      SympauthyContainer (boots & configures the server) and Client
                                  (OAuth client credentials: id + optional secret, public or
                                  confidential; authenticates a token request)
  .client                         HTTP clients for the server's APIs — the OAuth2 token endpoint
                                  (TokenClient/TokenResponse) and the Flow API (FlowApiClient/
                                  FlowResponse), plus SympauthyApiException. Usable standalone.
  .flow                           browser-free driver for SympAuthy's interactive login/authorization
                                  flow: mock frontend + container wiring, scripted runs, PKCE, TOTP
                                  (RFC 6238), per-page handlers, link-driven runs
  .internal.json                  JsonCodec, the wrapper over the relocated minimal-json parser
```

Dependency direction is one-way — `flow → client → internal.json` — and `client` never depends on
`flow`, so the API clients stay usable without the driver. Internal, non-published utilities go under
`com.sympauthy.testcontainers.internal.*`, the namespace Shadow relocates `minimal-json` into.

## Commands

Gradle (Kotlin DSL), wrapper 9.6.1, Java 17 bytecode target.

```bash
./gradlew test                              # fast, Docker-free unit tests (src/test/java)
./gradlew integrationTest                   # container-starting tests, REQUIRES Docker (src/integrationTest/java)
./gradlew build                             # compile + unit tests + sources/javadoc jars (NOT integrationTest)
./gradlew test --tests "SympauthyContainerTest.isMinimalByDefault"   # a single unit test
./gradlew integrationTest --tests "NestedConfigMapIT"                # a single integration test
```

`integrationTest` is a separate source set, not part of `check`/`build` — run it explicitly, and only
with a Docker (or Podman/Colima/…) engine available.

## Two source sets, two kinds of test

- **`src/test/java` (unit, no Docker)** calls the Docker-free `configure()` directly and asserts on the
  resulting `getCommandParts()` (program arguments) and `getEnv()`. Never starts a container. Note:
  `getDockerImageName()` resolves/pulls the image in Testcontainers 2.x, so assert the default image
  via the `DEFAULT_IMAGE_NAME`/`DEFAULT_TAG` constants instead of calling it.
- **`src/integrationTest/java` (IT, needs Docker)** — each scenario is a `*IT` subclass of
  `AbstractSympauthyContainerIT`. Boot a real container and assert on a signal present *only* when the
  config under test was genuinely applied, not merely that it booted. Existing scenarios watch for the
  opt-in `email_verified` claim in the discovery document (`EMAIL_CLAIM_MARKER`, via the shared
  `fetchDiscovery` helper); pick whatever signal best proves your path, and add new shared helpers to
  `AbstractSympauthyContainerIT`.
- **Flow unit tests are Docker-free too**: the mock frontend runs against the in-JVM stub
  `TestFlowServer`, whose `/authorize` redirects to the frontend's pages and whose Flow API returns
  scripted `redirect_url`s. It records each request's **raw** query, so a test can assert on what went
  over the wire (`RecordedRequest.queryParam` decodes one value back).

## Architecture of `SympauthyContainer`

SympAuthy is heavily configuration-driven, so the container exposes generic escape hatches instead of a
typed method per settings section. They map onto the **three Micronaut configuration mechanisms** —
fit new config capability into one of these rather than inventing a channel:

1. **Program arguments** (`-<key>=<value>`, appended via `withCommand`) — `withProperty` /
   `withProperties` / `withDatasource`. Backed by a `LinkedHashMap`, last value per key wins. Best for
   targeted scalar overrides.
2. **Environment profiles** (`MICRONAUT_ENVIRONMENTS`) — `withEnvironments(...)` *replaces* the set
   (default: `default` alone). Profiles: `default`, `mail`, `admin`, providers like `google`.
3. **External config files** (`MICRONAUT_CONFIG_FILES`) — `withConfigFile`, `withConfigContent`,
   `withYamlConfig`, `withJsonConfig`, `withConfig(Map)`. Preserves nested lists/objects (`rules`,
   providers, clients) that flatten badly as indexed program arguments. Later files override earlier.

Invariants to preserve:

- **Everything is deferred to `configure()`.** The `with*` methods only accumulate into fields;
  `configure()` (called by Testcontainers right before start, and directly by unit tests) materializes
  them into env vars and the command line.
- **The container owns `auth.issuer` and `urls.root`** — `configure()` pins these *last* so they beat
  caller-supplied values; the issuer must stay host-reachable.
- **The container says TLS ends nowhere, as a default.** The server requires `server.ssl.termination`
  and refuses an `http` root/issuer unless it is `none`, so the constructor mounts
  `CONTAINER_CONFIG_PATH` (`server.ssl.termination: none`) as the **first** config file — never a
  program argument — so a test's own config file or program argument can name another value. A
  profile cannot: every mounted file outranks it. `MICRONAUT_CONFIG_FILES` is therefore always set.
- **Host port is pinned up front.** The constructor allocates a free port and `addFixedExposedPort`s
  it, because the issuer/discovery URL is baked into startup config. That is also what makes
  `getBaseUrl()`/`getIssuerUrl()` stable and callable before `start()`, and lets instances run in
  parallel on distinct ports.
- **Precedence (highest first):** container-managed issuer/root URL > program arguments > mounted
  config files (later over earlier, the container's own TLS default first and so lowest) >
  `MICRONAUT_ENVIRONMENTS` profiles > the image's bundled defaults. Micronaut ranks every
  `MICRONAUT_CONFIG_FILES` entry above every `application-<env>.yml`, so a profile overrides no file.
- **No JSON dependency in the published API.** `withConfig(Map)` serializes via the in-house
  `toJson`/`appendJson` — extend the serializer rather than adding a JSON library *for the container*.
  (`client`/`flow` do parse JSON, but via the shaded parser; see "Dependency versioning".)
- **Default image is `ghcr.io/sympauthy/sympauthy-nightly:latest`** (only a nightly is published); the
  constructor `assertCompatibleWith`s it, so a non-nightly reference is rejected.

### Admin API and bootstrap invitations

Built from the same escape hatches — no new channel:

- **`withAdmin()`** *adds* the `admin` environment (keeping `default`), unlike `withEnvironments`, which
  replaces. That env ships the Admin API/UI, an `admin` audience, the `is_sympauthy_admin` claim, a
  scope-granting rule, a `first-admin` bootstrap invitation, and a public `admin` client whose redirect
  is SympAuthy's own `/admin/callback` — so it is **not** usable with the mock frontend. Use
  **`withAdminClient(registry, scopes…)`** instead: it generates an `admin`-audience public client wired
  to the frontend via `withConfig(Map)` and calls `registry.withScopes(...)` to keep client and
  authorize request in sync. It states `kind: first-party`, which the server requires of every client —
  so does every client an IT declares, through `AbstractSympauthyContainerIT.registryClient(registry)`.
- **`withBootstrapInvitation(id, audience[, claims])`** writes flat `invitations.<id>.*` program
  arguments and deliberately sets **no** `url-template`, so SympAuthy logs the raw `Token: <token>`.
  Invitations bind to an *audience*, not a client — never declare two for one audience in a single run
  (`BootstrapInvitationManager` revokes the prior one).
- **`getBootstrapInvitationToken(id)`** (after `start()`) polls `getLogs()`. The invitation is created
  on `ServiceReadyEvent` and only while no user has consented for its audience, so read it on a fresh
  instance before redeeming. Parsing lives in the Docker-free static `parseBootstrapToken(logs, id)`,
  which handles both log forms (`Token: <token>` and `Registration URL: …invitation_token=<token>`).
- **Redemption goes through the interactive flow** (`InteractiveFlow.withInvitationToken`);
  `AdminApiWithBootstrapInvitationIT` proves the path end to end, and
  `AbstractSympauthyContainerIT.apiGet` is the shared bearer-GET helper for any authenticated API.

## Driving the interactive flow

The `.flow` package drives SympAuthy's [interactive flow](https://sympauthy.github.io/functional/interactive_flow.html)
via its [Flow API](https://sympauthy.github.io/technical/api/flow.html), so a test reaches an
authorization code (and tokens) without a browser.

**`InteractiveFlowRegistry` mocks the flow *frontend*, not a client.** It runs a
`com.sun.net.httpserver.HttpServer` serving the flow's pages (`/sign-in`, `/sign-up`, `/confirm`,
`/collect-claims`, `/validate-claims`, `/consent`, the four `mfa-*` pages, `/error`) plus the client's
`/callback`.
One registry hosts one `flows.<id>` definition and one client, but any number of `InteractiveFlow`s —
each a single scripted run minted with `registry.newFlow()`. SympAuthy owns the orchestration: each
Flow API response's `redirect_url` decides the next page, and a redirect-following HTTP client
("browser") rides the 303s until `/callback` captures the code. The browser hits SympAuthy only at
`/authorize`; the pages call the Flow API server-side.

Lifecycle (page URLs must be in startup config, so the server binds first): `forClient(Client)` →
`newFlow().with*Handler(...)` → `container.withFlows(registry)` → `container.start()` → `flow.run()` →
`AuthorizationResult` → `exchange()`. Authorize/token endpoints come from the **discovery document**,
never hardcoded. Register one flow per run and run them in order (sign up, then sign in as that user):
each `run()` starts a fresh browser session.

Rules when extending:

- **`SympauthyContainer.withFlows(registry)`** is the one place the core container depends on the flow
  package (chosen for ergonomics). It contributes **only** the `flows.<id>` definition, via
  `withProperties`. The **client is the caller's** to define (`clients.<id>` with
  `registry.clientId()`, `authorizationFlow` `registry.flowId()`, `allowed-redirect-uris` including
  `registry.redirectUri()`).
- **`FlowApiClient` lives in the `client` package**, not `flow` — it is an HTTP client for a server API,
  like `TokenClient`, and both throw `SympauthyApiException`. It encapsulates the state transport:
  **GET carries the state as `?state=<jwt>`, POST carries it in an `Authorization: State <jwt>` header.**
- **Registry vs. flow split:** the registry owns shared, container-facing state (server/port,
  `clientId`/`flowId`/`scopes`, `attach`/`flowProperties`, dispatch routing); `InteractiveFlow` carries
  only per-run callbacks and delegates `run()` to `registry.run(this)`.
- **Callbacks are segregated single-method interfaces** (`SignInHandler`, `SignUpHandler`,
  `ClaimsHandler`, `ConfirmHandler`, `ConsentHandler`, `ValidationCodeHandler`, `StepListener`, …),
  registered per flow. A page reached without its handler throws; `StepListener` observes *every* page.
  Do not collapse the split.
- **A page that asks the person to decide has no default answer.** The confirm and consent pages throw
  `UnsupportedFlowStepException` when reached without their handler, so a test always states what the
  person decides there. Only what decides nothing on the person's behalf gets a default — an MFA
  selection the flow lets them skip, the TOTP enrollment code computed from the secret. A page whose
  `GET` answers `redirect_url` alone asks nothing and is followed without a handler.
- **Accepting consent sends back exactly the `scopes` the page listed** — the mock never sends another
  list. What the server does with a stale or missing list is its own rule; `FlowApiClient.acceptConsent`
  takes any list for a test driving the API by hand.
- **Prefer `withAuthorizationParam(name, value)` over adding a named setter** for each new spec
  parameter (`claims`, `max_age`, `prompt`, …). It is applied *after* the computed parameters and
  url-encoded. `withNonce`/`withInvitationToken` stay as the ergonomic spelling for theirs.
  `RESERVED_AUTHORIZATION_PARAMS` (`response_type`, `client_id`, `redirect_uri`, `scope`, `state`,
  `code_challenge`, `code_challenge_method`) are **refused** — they are what makes
  `AuthorizationResult.exchange()` work afterwards.
- **PKCE `S256` is always sent**, for public and confidential clients alike. A confidential client's
  secret goes as `client_secret_post` (default) or `client_secret_basic`; the config key is **`secret`**
  and `public` defaults to `false`. `AuthorizationResult.codeVerifier()` exposes the run's verifier, so
  a scenario can issue its own token request (`ExchangeCodeWithOwnTokenRequestIT`) — prefer that over
  opening the reserved `code_challenge` params.
- **A step's `client()` comes from the session's context**, not the step body (the server stopped sending
  it there): the registry reads `GET /api/v1/flow/context` lazily, once per run, into one `SessionContext`
  it passes to each resource's `fromMap` — a new context field is a change to that record, not to the
  factories. Lazily, because the callback's `state` is the OAuth state, not the flow's, and after a page
  records its step, so a missing handler still reports first. A non-2xx context fails the run rather than
  answering a `null` client, which reads as "the context names none".
- **Traversed steps accumulate on the flow**: `emit(...)` appends each `FlowStep` before notifying the
  listener, and `stepTypes()` exposes the path — the boilerplate-free way to assert on it.
  `StepListener` stays for reacting to a step as it happens.
- **Coverage:** password happy path, the confirm and consent steps, and TOTP MFA (auto-driven via the
  dependency-free `Totp`). `/validate-claims` throws `UnsupportedFlowStepException` — the seam for a
  future email/SMS-validation tier. `flowProperties()` **always** emits `confirm`, `consent` and the four
  `mfa-*` page URLs, so enabling MFA is just `container.withMfa()`, and a third-party client needs no
  flow setup of its own. Confirm and MFA go unused while their step is off; a declared consent page is
  not inert — it is what `prompt=consent` reaches, where a flow without one answers `consent_required`,
  so a scenario needing that answer cannot use the registry as is.
- **Link-driven runs for server-initiated flows:** the test calls the entry point itself, then
  `driveFrom(startUrl, returnUrl)` + `drive()` → `FlowResult`/`FlowOutcome`. Such a flow
  resolves its pages from `templates.clients.default.authorization-flow`, so point that at the registry.
  The server returns every outcome to **one** URL (the start request's `return_uri`, else the client's
  `clients.<id>.return-uri`), so the outcome is read from its `sympauthy_flow_error` parameter, never the
  path: absent → `SUCCESS`, `auth.interactive_flow_session.cancelled` → `CANCELED`, other → `FAILED`.
  `FlowResult.returnState()` reads the echoed `sympauthy_return_state`; asserting on it is the test's job.
- **An authorization picked up from one of its pages is a link-driven run too**, whose return URL is the
  registry's `redirectUri()`. That is the one return URL read differently: an authorization's redirect
  carries none of the return parameters, so `error=access_denied` → `CANCELED` (SympAuthy sends it when the
  person left, and also when the authorization expired or failed once they were in it), other `error` →
  `FAILED`, `code` → `SUCCESS`. A redirect carrying neither a `code` nor an `error` fails the run. `run()`
  reads the callback through the same `CallbackRedirect`, so the two agree on any redirect. The test started the authorization, so it holds the PKCE
  verifier; the run hands back the code, never an `AuthorizationResult`.
- **Leaving a flow follows the step's `cancel_url`** (a `GET` the server 303s to the hand-back), exposed as
  `cancelUrl()` on the step resources. `ConfirmDecision.CANCEL` and `ConsentDecision.DECLINE` send the
  browser there and fail the run when the step offers none — never hand-build `/api/v1/flow/cancel`.
- **Flow keys are flat and validated at startup** — `flows.<id>.{type, sign-in, sign-up, collect-claims,
  validate-claims, error}` must all be present, else `/authorize` returns HTTP 500 `config.invalid`
  while the container still boots (the readiness printer only logs the errors).
- **Sending vs. echoing:** the module only *sends* the nonce, extra authorize params and the client
  secret — those are verified Docker-free. Proving the server echoes/accepts them belongs in SympAuthy's
  own integration tests, not here. More generally, **an IT never tests the server's implementation**
  (what it stores, echoes, or decides — e.g. that an admin-started session names no client): it proves
  only the module's side of the wire against a real server. How the module maps each server answer
  (absent fields, `null`s) is a Docker-free unit test against `TestFlowServer`.

## Dependency versioning

Dependencies live in the version catalog `gradle/libs.versions.toml`, referenced via `libs.*`.

- The catalog keeps **two** Testcontainers versions on purpose: `testcontainers-min` (`2.0.0`), which the
  `api` dependency is pinned to, and `testcontainers` (`2.0.5`), which tests build against. Declaring
  `api` against the **lowest** supported release widens compatibility (Gradle resolves to the highest
  requested version). The module is Testcontainers **2.x only**.
- The JSON parser (`minimal-json`) is **bundled and relocated**, not exposed: a dedicated `shade`
  configuration (extended into `compileOnly`/`testImplementation`) plus `com.gradleup.shadow` relocating
  it into `com.sympauthy.testcontainers.internal.json` — where our untouched `JsonCodec` wrapper already
  lives. The published artifact is that shadow jar and the POM is hand-built (`pom.withXml`) to list
  **only** `testcontainers`. Prefer this shade-and-relocate approach for any new runtime dependency.
  Verify with `jar tf` (classes under `internal/json/`) and `generatePomFileForMavenPublication`.
- `nimbus-jose-jwt` is **test-only** (parses id_tokens in the flow ITs) — neither shaded nor published.
- **`JsonCodec` is the only class that touches the parser**, so swapping parsers stays a one-file change.

## Repository workflow

**Merging PRs** — always squash, and leave no branch behind (remote *and* local); afterwards the working
copy sits on `main` at the merged history:

```bash
gh pr merge <number> --squash --delete-branch
git checkout main && git pull
git branch -d <branch>     # safety net; --delete-branch usually removes it already
```

**Documenting a change** — the pages live in `sympauthy/sympauthy.github.io`, whose `main` documents
the released version and is deployed on every push. A documentation pull request for a change not yet
released targets the branch `testcontainers/X.Y.Z`, named like the issue's milestone — created from the
site's `main` when it does not exist yet — and its documentation issue goes in the milestone of the
same name there. Only a correction to what is already released targets `main`. See
[Publishing](https://github.com/sympauthy/sympauthy.github.io/blob/main/docs/design/publishing.md).

**Cutting a release** — the manually dispatched `Release` workflow (`.github/workflows/release.yml`)
reads the version straight from `gradle.properties`. During a cycle `version` sits at a patch
placeholder (e.g. `0.6.1` after `0.6.0` shipped): that marks `main` as past the last release, it is
**not** the next version. The release version is the caller's choice, so the dance is bump → dispatch →
bump again, both bumps committed **straight to `main`** (no PR):

```bash
sed -i '' 's/^version=.*/version=0.7.0/' gradle.properties
git commit -am "Bump version to 0.7.0" && git push origin main

gh workflow run release.yml --ref main
gh run list --workflow=release.yml --limit 1          # grab the run id
gh run watch <run-id> --exit-status --interval 15

sed -i '' 's/^version=.*/version=0.7.1/' gradle.properties
git commit -am "Bump version to 0.7.1 for next cycle" && git push origin main
```

The workflow refuses `-SNAPSHOT` and any version already in GitHub Packages, runs unit **and**
integration tests, publishes, then tags `v<version>` and creates the release — tag and release only
after a successful publish, so a failed run leaves nothing behind.

- **The pages follow the release**: once it is published, merge `testcontainers/<version>` into the
  site's `main` with a merge commit (`gh pr merge <n> --merge --delete-branch`), so they go live with it.
- **A published version is final**: the duplicate check blocks a re-release, so confirm the number first.
- **`skip_integration_tests=true` is for one case only** — the SympAuthy image the ITs need isn't
  published yet. Otherwise leave it off; green ITs on the last PR run are the signal the nightly fits.
- **Nothing else carries the version**: the README snippet is a literal `x.x.x` and there is no
  CHANGELOG, so `gradle.properties` is the single edit.
