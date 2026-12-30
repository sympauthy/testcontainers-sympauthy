package com.sympauthy.testcontainers;

import com.sympauthy.testcontainers.flow.InteractiveFlowRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Configuration tests for {@link SympauthyContainer}. These do not start Docker &mdash; they call
 * the (Docker-free) {@link SympauthyContainer#configure()} and assert the resulting program
 * arguments ({@link SympauthyContainer#getCommandParts()}) and environment
 * ({@link SympauthyContainer#getEnv()}) are wired correctly. Container-starting checks live in the
 * {@code *IT} classes of the separate {@code integrationTest} source set.
 *
 * <p>Note: {@code GenericContainer#getDockerImageName()} resolves (pulls) the image in
 * Testcontainers 2.x, so it is deliberately not called here &mdash; the default image is asserted
 * via the static constant instead.
 */
class SympauthyContainerTest {

    /** Runs the Docker-free {@code configure()} and returns the generated program arguments. */
    private static List<String> commandOf(SympauthyContainer container) {
        container.configure();
        return Arrays.asList(container.getCommandParts());
    }

    /**
     * The file copied to {@code target}, or {@code null}. Testcontainers deprecates the accessor but
     * offers no public replacement.
     */
    @SuppressWarnings("deprecation")
    private static MountableFile mountedFile(SympauthyContainer container, String target) {
        return container.getCopyToFileContainerPathMap().entrySet().stream()
                .filter(entry -> entry.getValue().equals(target))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    /** Returns the {@code KEY=value} environment entry for {@code key}, or {@code null}. */
    private static String envValue(SympauthyContainer container, String key) {
        container.configure();
        return container.getEnv().stream()
                .filter(entry -> entry.startsWith(key + "="))
                .map(entry -> entry.substring(key.length() + 1))
                .findFirst()
                .orElse(null);
    }

    @Test
    void usesThePinnedReleasedImageByDefault() throws IOException {
        // Read from the file rather than handed over by the build, so any runner checks the same pin.
        Properties gradle = new Properties();
        try (Reader reader = Files.newBufferedReader(Path.of("gradle.properties"))) {
            gradle.load(reader);
        }
        assertEquals(
                "ghcr.io/sympauthy/sympauthy",
                SympauthyContainer.DEFAULT_IMAGE_NAME.getUnversionedPart());
        assertEquals(gradle.getProperty("sympauthyVersion"), SympauthyContainer.DEFAULT_TAG);
    }

    @Test
    void derivesDiscoveryUrlFromTheIssuer() {
        SympauthyContainer container = new SympauthyContainer();

        assertEquals(8080, SympauthyContainer.SYMPAUTHY_PORT);
        assertTrue(container.getIssuerUrl().startsWith("http://localhost:"));
        assertEquals(container.getBaseUrl(), container.getIssuerUrl());
        assertEquals(
                container.getIssuerUrl() + "/.well-known/openid-configuration",
                container.getOpenIdConfigurationUrl());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ghcr.io/sympauthy/sympauthy:latest",
            "ghcr.io/sympauthy/sympauthy:0.5.0",
            "ghcr.io/sympauthy/sympauthy-nightly:latest",
            "ghcr.io/sympauthy/sympauthy-nightly:pr-42"})
    void acceptsAnyTagOfTheReleasedOrNightlyImage(String image) {
        assertDoesNotThrow(() -> new SympauthyContainer(image));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ghcr.io/sympauthy/sympauthy", "ghcr.io/sympauthy/sympauthy-nightly"})
    void acceptsAnImageDeclaredASubstituteForEither(String original) {
        assertDoesNotThrow(() -> new SympauthyContainer(
                DockerImageName.parse("sympauthy:it").asCompatibleSubstituteFor(original)));
    }

    @Test
    void rejectsAnImageOfAnotherRepository() {
        assertThrows(
                IllegalStateException.class,
                () -> new SympauthyContainer("ghcr.io/other/sympauthy:0.5.0"));
    }

    @Test
    void isMinimalByDefault() {
        SympauthyContainer container = new SympauthyContainer();

        List<String> command = commandOf(container);
        // Only the default environment; the admin environment is now opt-in.
        assertEquals("default", envValue(container, "MICRONAUT_ENVIRONMENTS"));
        // The in-memory H2 datasource and the pinned URLs are always present...
        assertTrue(
                command.contains("-r2dbc.datasources.default.url=" + SympauthyContainer.IN_MEMORY_H2_URL),
                command.toString());
        assertTrue(command.contains("-auth.issuer=" + container.getIssuerUrl()), command.toString());
        assertTrue(command.contains("-urls.root=" + container.getIssuerUrl()), command.toString());
        // ...but the previously baked-in auth/claim conveniences are not.
        assertFalse(command.contains("-auth.by-password.enabled=true"), command.toString());
        assertFalse(command.contains("-auth.identifier-claims=email"), command.toString());
        assertFalse(command.contains("-claims.email.enabled=true"), command.toString());
        // The only config file mounted by default is the container's own.
        assertEquals(SympauthyContainer.CONTAINER_CONFIG_PATH, envValue(container, "MICRONAUT_CONFIG_FILES"));
    }

    @Test
    void saysTlsEndsNowhereAsADefaultAnyTestConfigurationOverrides() {
        SympauthyContainer container = new SympauthyContainer()
                .withYamlConfig("server:\n  ssl:\n    termination: server\n");

        // Written as a config file, not on the command line beside the issuer and the root, and mounted
        // first, so a file a test adds later overrides it.
        List<String> command = commandOf(container);
        assertFalse(command.stream().anyMatch(part -> part.startsWith("-server.ssl.")), command.toString());
        assertEquals(
                SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/inline-0.yml",
                envValue(container, "MICRONAUT_CONFIG_FILES"));
        assertEquals(
                "server:\n  ssl:\n    termination: none\n",
                container.inlineConfigContent(SympauthyContainer.CONTAINER_CONFIG_PATH));
    }

    @Test
    void exposesPropertiesAsProgramArguments() {
        SympauthyContainer container = new SympauthyContainer()
                .withProperty("auth.by-password.enabled", "true")
                .withProperties(Map.of("claims.email.enabled", "true"));

        List<String> command = commandOf(container);
        assertTrue(command.contains("-auth.by-password.enabled=true"), command.toString());
        assertTrue(command.contains("-claims.email.enabled=true"), command.toString());
    }

    @Test
    void serializesNestedMapsAndListsToJson() {
        Map<String, Object> byPassword = new LinkedHashMap<>();
        byPassword.put("enabled", true);
        Map<String, Object> auth = new LinkedHashMap<>();
        auth.put("by-password", byPassword);
        auth.put("identifier-claims", List.of("email"));
        Map<String, Object> rule = new LinkedHashMap<>();
        rule.put("scopes", List.of("admin"));
        rule.put("behavior", "grant");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("auth", auth);
        config.put("rules", List.of(rule)); // a list of objects — exactly what flattening handled poorly

        assertEquals(
                "{\"auth\":{\"by-password\":{\"enabled\":true},\"identifier-claims\":[\"email\"]},"
                        + "\"rules\":[{\"scopes\":[\"admin\"],\"behavior\":\"grant\"}]}",
                SympauthyContainer.toJson(config));
    }

    @Test
    void escapesJsonStringValues() {
        assertEquals(
                "{\"note\":\"a\\\"b\\\\c\\nd\"}",
                SympauthyContainer.toJson(Map.of("note", "a\"b\\c\nd")));
    }

    @Test
    void nestedConfigIsMountedAsJsonFile() {
        SympauthyContainer container = new SympauthyContainer()
                .withConfig(Map.of("claims", Map.of("email", Map.of("enabled", true))));

        // withConfig no longer emits program arguments; it mounts a JSON config file instead.
        List<String> command = commandOf(container);
        assertFalse(command.contains("-claims.email.enabled=true"), command.toString());
        assertEquals(
                SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/inline-0.json",
                envValue(container, "MICRONAUT_CONFIG_FILES"));
    }

    @Test
    void datasourceOverridesTheDefault() {
        SympauthyContainer container = new SympauthyContainer()
                .withDatasource("r2dbc:postgresql://db:5432/sympauthy", "user", "pass");

        List<String> command = commandOf(container);
        assertTrue(
                command.contains("-r2dbc.datasources.default.url=r2dbc:postgresql://db:5432/sympauthy"),
                command.toString());
        assertTrue(command.contains("-r2dbc.datasources.default.username=user"), command.toString());
        assertTrue(command.contains("-r2dbc.datasources.default.password=pass"), command.toString());
        // The default H2 URL must have been replaced, not appended.
        assertFalse(
                command.contains("-r2dbc.datasources.default.url=" + SympauthyContainer.IN_MEMORY_H2_URL),
                command.toString());
    }

    @Test
    void containerPinsAlwaysOverrideCallerSuppliedUrls() {
        SympauthyContainer container = new SympauthyContainer()
                .withProperty("urls.root", "http://not-reachable.example")
                .withProperty("auth.issuer", "http://not-reachable.example");

        List<String> command = commandOf(container);
        assertTrue(command.contains("-urls.root=" + container.getIssuerUrl()), command.toString());
        assertTrue(command.contains("-auth.issuer=" + container.getIssuerUrl()), command.toString());
        assertFalse(command.contains("-urls.root=http://not-reachable.example"), command.toString());
        assertFalse(command.contains("-auth.issuer=http://not-reachable.example"), command.toString());
    }

    @Test
    void environmentsReplaceTheDefaultSet() {
        SympauthyContainer container = new SympauthyContainer()
                .withEnvironments("default", "admin", "google");

        assertEquals("default,admin,google", envValue(container, "MICRONAUT_ENVIRONMENTS"));
    }

    @Test
    void withAdminAddsTheAdminEnvironmentIdempotently() {
        SympauthyContainer container = new SympauthyContainer().withAdmin().withAdmin();

        // Unlike withEnvironments, withAdmin keeps default and adds admin once (no duplicates).
        assertEquals("default,admin", envValue(container, "MICRONAUT_ENVIRONMENTS"));
    }

    @Test
    void bootstrapInvitationBecomesProgramArguments() {
        SympauthyContainer container = new SympauthyContainer()
                .withBootstrapInvitation("first-admin", "admin", Map.of("is_sympauthy_admin", "true"));

        List<String> command = commandOf(container);
        assertTrue(command.contains("-invitations.first-admin.audience=admin"), command.toString());
        assertTrue(
                command.contains("-invitations.first-admin.claims.is_sympauthy_admin=true"),
                command.toString());
        // No url-template is set, so SympAuthy logs the raw token rather than a registration URL.
        assertFalse(
                command.stream().anyMatch(part -> part.startsWith("-invitations.first-admin.url-template=")),
                command.toString());
    }

    @Test
    void bootstrapInvitationWithoutClaimsSetsOnlyTheAudience() {
        SympauthyContainer container = new SympauthyContainer()
                .withBootstrapInvitation("guest", "app");

        List<String> command = commandOf(container);
        assertTrue(command.contains("-invitations.guest.audience=app"), command.toString());
        assertFalse(
                command.stream().anyMatch(part -> part.startsWith("-invitations.guest.claims.")),
                command.toString());
    }

    @Test
    void adminClientIsMountedAsAConfigFile() {
        try (InteractiveFlowRegistry registry =
                InteractiveFlowRegistry.forClient(Client.publicClient("admin-app")).withFlowId("admin-flow")) {
            SympauthyContainer container = new SympauthyContainer()
                    .withAdmin()
                    .withAdminClient(registry, "admin:users:read");

            // The client carries nested lists (redirect-uris, scopes), so it goes through the
            // config-file channel rather than program arguments.
            assertEquals(
                    SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/inline-0.json",
                    envValue(container, "MICRONAUT_CONFIG_FILES"));
            List<String> command = commandOf(container);
            assertFalse(
                    command.stream().anyMatch(part -> part.startsWith("-clients.")),
                    command.toString());
            // The server requires every client to state its kind.
            String content = container.inlineConfigContent("/config/inline-0.json");
            assertTrue(content.contains("\"admin-app\":{\"audience\":\"admin\",\"kind\":\"first-party\""),
                    content);
        }
    }

    @Test
    void withMfaEnablesOptionalTotp() {
        SympauthyContainer container = new SympauthyContainer().withMfa();

        List<String> command = commandOf(container);
        assertTrue(command.contains("-mfa.totp.enabled=true"), command.toString());
        assertTrue(command.contains("-mfa.required=false"), command.toString());
    }

    @Test
    void withFlowsAlwaysDeclaresTheConfirmConsentAndMfaPageKeys() {
        try (InteractiveFlowRegistry registry =
                        InteractiveFlowRegistry.forClient(Client.publicClient("app")).withFlowId("f")) {

            // The frontend serves them, SympAuthy requires the consent key once the flow serves a client whose
            // authorization asks for consent, and the four MFA keys once MFA is on, so withFlows always declares
            // the confirm + consent + MFA page URLs. Confirm and MFA go unused while their step is off; a
            // declared consent page is what prompt=consent reaches instead of consent_required.
            List<String> command = commandOf(new SympauthyContainer().withFlows(registry));
            for (String key : List.of("confirm", "consent", "mfa-selection-for-enrollment", "mfa-selection-for-challenge",
                    "mfa-totp-enroll", "mfa-totp-challenge")) {
                assertTrue(
                        command.stream().anyMatch(part -> part.startsWith("-flows.f." + key + "=http://localhost:")),
                        "expected a flows.f." + key + " page URL in: " + command);
            }
        }
    }

    @Test
    void parsesTheRawTokenLogForm() {
        String logs = "12:00:00 INFO  BootstrapInvitationManager - Bootstrap invitation 'custom' "
                + "created for audience 'app'. Token: abc123_DEF-456\n";

        assertEquals("abc123_DEF-456", SympauthyContainer.parseBootstrapToken(logs, "custom"));
    }

    @Test
    void parsesTheRegistrationUrlLogForm() {
        String logs = "12:00:00 INFO  BootstrapInvitationManager - Bootstrap invitation 'first-admin' "
                + "created for audience 'admin'. Registration URL: "
                + "http://localhost:49172/admin/register?invitation_token=xyz789-TOK_en\n";

        assertEquals("xyz789-TOK_en", SympauthyContainer.parseBootstrapToken(logs, "first-admin"));
    }

    @Test
    void returnsNullWhenNoTokenIsLoggedForTheId() {
        String logs = "Bootstrap invitation 'other' created for audience 'app'. Token: nope\n";

        assertNull(SympauthyContainer.parseBootstrapToken(logs, "first-admin"));
        assertNull(SympauthyContainer.parseBootstrapToken(null, "first-admin"));
    }

    @Test
    void inlineConfigContentPopulatesConfigFilesEnv() {
        SympauthyContainer container = new SympauthyContainer()
                .withYamlConfig("auth:\n  by-password:\n    enabled: true\n")
                .withJsonConfig("{\"claims\":{\"email\":{\"enabled\":true}}}");

        String configFiles = envValue(container, "MICRONAUT_CONFIG_FILES");
        assertEquals(SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/inline-0.yml,/config/inline-1.json", configFiles);
    }

    @Test
    void mountedConfigFilePopulatesConfigFilesEnv(@TempDir Path dir) throws Exception {
        Path file = Files.createFile(dir.resolve("sympauthy-config.yml"));
        SympauthyContainer container = new SympauthyContainer()
                .withConfigFile(MountableFile.forHostPath(file));

        String configFiles = envValue(container, "MICRONAUT_CONFIG_FILES");
        assertEquals(SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/0.yml", configFiles);
        assertNotNull(mountedFile(container, "/config/0.yml"));
    }

    @Test
    void mountedConfigFileWithCommaInNameStaysOneEntry(@TempDir Path dir) throws Exception {
        Path file = Files.createFile(dir.resolve("a,b.yml"));
        SympauthyContainer container = new SympauthyContainer()
                .withConfigFile(MountableFile.forHostPath(file));

        String configFiles = envValue(container, "MICRONAUT_CONFIG_FILES");
        assertEquals(SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/0.yml", configFiles);
        assertNotNull(mountedFile(container, "/config/0.yml"));
    }

    @Test
    void mountedConfigFileExtensionIsLowerCased(@TempDir Path dir) throws Exception {
        Path file = Files.createFile(dir.resolve("Sympauthy.YML"));
        SympauthyContainer container = new SympauthyContainer()
                .withConfigFile(MountableFile.forHostPath(file));

        String configFiles = envValue(container, "MICRONAUT_CONFIG_FILES");
        assertEquals(SympauthyContainer.CONTAINER_CONFIG_PATH + ",/config/0.yml", configFiles);
    }

    @Test
    void mountedConfigFileIsReadableByAll(@TempDir Path dir) throws Exception {
        Path file = Files.createFile(dir.resolve("owner-only.yml"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        SympauthyContainer container = new SympauthyContainer()
                .withConfigFile(MountableFile.forHostPath(file));

        assertEquals(0644, mountedFile(container, "/config/0.yml").getFileMode() & 0777);
    }
}
