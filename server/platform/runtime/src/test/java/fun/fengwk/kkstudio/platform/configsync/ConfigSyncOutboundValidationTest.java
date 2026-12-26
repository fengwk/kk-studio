package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.net.URI;
import java.util.List;

class ConfigSyncOutboundValidationTest {

  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);

  @Test
  void acceptsPortableProviderDestinationsAndRejectsPrivateOrMalformedLiterals() {
    // Public destinations are portable; explicit private addresses require policy authorization.
    ConfigSyncOutboundValidation validation = validation("");
    assertDoesNotThrow(() -> validation.validate(plan(List.of(), List.of())));
    assertDoesNotThrow(
        () -> validation.validate(plan(List.of(providerWithoutBaseUrl()), List.of())));
    assertDoesNotThrow(
        () ->
            validation.validate(plan(List.of(provider("https://api.example.com/v1")), List.of())));
    assertThrows(
        DomainException.class,
        () -> validation.validate(plan(List.of(provider("http://127.0.0.1:8080")), List.of())));
    assertThrows(
        DomainException.class,
        () -> validation.validate(plan(List.of(provider("http://012.0.0.1")), List.of())));
    assertThrows(
        DomainException.class,
        () -> validation.validate(plan(List.of(provider("http://[fe80::1%25eth0]")), List.of())));
    assertThrows(
        DomainException.class,
        () ->
            validation.validate(
                plan(List.of(provider("https://api.example.com/path?q=secret")), List.of())));
  }

  // Short numeric host forms are rejected instead of being interpreted as addresses.
  @Test
  void rejectsSingleComponentNumericDestination() {
    var plan = plan(List.of(provider("http://2130706433")), List.of());
    var error = assertThrows(DomainException.class, () -> validation("").validate(plan));
    assertEquals("provider destination is not allowed: provider", error.getMessage());
  }

  // IPv6 literals are checked against the allowlist without a DNS lookup.
  @Test
  void privateIpv6DestinationRequiresAllowlist() {
    var plan = plan(List.of(provider("http://[fd00::1]")), List.of());
    var error = assertThrows(DomainException.class, () -> validation("").validate(plan));
    assertEquals("provider destination is not allowed: provider", error.getMessage());
    assertDoesNotThrow(() -> validation("fd00::/8").validate(plan));
  }

  @Test
  void allowlistAllowsPrivateProviderAddressAndLocalhostAliases() {
    // Explicit host and network allowlists permit only addresses covered by the configured policy.
    ConfigSyncOutboundValidation hosts = validation("127.0.0.1,127.0.0.0/8,localhost");
    assertDoesNotThrow(
        () -> hosts.validate(plan(List.of(provider("http://127.0.0.1:8080")), List.of())));
    assertDoesNotThrow(
        () -> hosts.validate(plan(List.of(provider("http://service.localhost:8080")), List.of())));
    assertDoesNotThrow(
        () -> hosts.validate(plan(List.of(provider("http://localhost.:8080")), List.of())));
    ConfigSyncOutboundValidation network = validation("10.0.0.0/8");
    assertDoesNotThrow(
        () -> network.validate(plan(List.of(provider("http://10.2.3.4:8080")), List.of())));
    assertThrows(
        DomainException.class,
        () -> network.validate(plan(List.of(provider("http://192.168.1.2:8080")), List.of())));
  }

  @Test
  void validatesPortableUrlSyntax() {
    // Portable destinations must be valid absolute outbound URIs without fragments or queries.
    assertNull(ConfigSyncOutboundValidation.portableUrl(null));
    assertEquals(
        URI.create("https://api.example/v1"),
        ConfigSyncOutboundValidation.portableUrl("https://api.example/v1"));
    assertThrows(
        DomainException.class, () -> ConfigSyncOutboundValidation.portableUrl("ftp://api.example"));
    assertThrows(
        DomainException.class,
        () -> ConfigSyncOutboundValidation.portableUrl("https://api.example#fragment"));
  }

  private ConfigSyncOutboundValidation validation(String allowlist) {
    SystemSettings base = SystemSettingsTestFixture.DEFAULT;
    SystemSettings settings =
        new SystemSettings(
            base.tool(),
            base.aiRuntime(),
            base.environment(),
            new SystemSettings.BackendNetwork(null, "", allowlist),
            base.storageMedia(),
            base.mux(),
            base.advanced());
    return new ConfigSyncOutboundValidation(new SystemSettingsSnapshot(settings));
  }

  private ConfigSyncParser.ProviderSpec providerWithoutBaseUrl() {
    return parser
        .parse(
            "format: kk-studio-user-config-v1\nproviders:\n"
                + "  - name: provider\n"
                + "    providerType: openai\n")
        .providers()
        .get(0);
  }

  private ConfigSyncParser.ProviderSpec provider(String baseUrl) {
    return parser
        .parse(
            "format: kk-studio-user-config-v1\nproviders:\n"
                + "  - name: provider\n"
                + "    providerType: openai\n"
                + "    baseUrl: \""
                + baseUrl
                + "\"\n")
        .providers()
        .get(0);
  }

  private static ConfigSyncPlan plan(
      List<ConfigSyncParser.ProviderSpec> providers, List<ConfigSyncPlan.PluginImport> plugins) {
    return new ConfigSyncPlan(
        providers,
        List.of(),
        List.of(),
        List.of(),
        plugins,
        List.<ConfigSyncRef>of(),
        List.<ConfigSyncSkipped>of());
  }
}
