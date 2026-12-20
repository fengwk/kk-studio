package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.net.URI;
import java.util.List;

class ConfigSyncOutboundValidationTest {

  private static final String PLUGIN_ID = "custom.outbound.plugin";

  private final PluginHttpClient pluginHttpClient = mock(PluginHttpClient.class);
  private final ConfigSyncYaml yaml = new ConfigSyncYaml();
  private final ConfigSyncParser parser = ConfigSyncFixtures.parser(yaml);

  @Test
  void acceptsPortableProviderDestinationsAndRejectsPrivateOrMalformedLiterals()
      throws PluginHttpClient.DestinationException {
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
    verify(pluginHttpClient, never()).validate(any());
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
  void validatesPluginDeclaredDestinationsFromPortableValuesRegardlessOfPluginIdOrFieldName()
      throws Exception {
    // Plugin-declared destinations are checked even without legacy IDs, baseUrl, or enabled fields.
    ConfigSyncFixtures.AgentDependencyPlugin plugin =
        new ConfigSyncFixtures.AgentDependencyPlugin(PLUGIN_ID);
    ConfigSyncOutboundValidation validation = validation("", plugin);
    String values =
        "{\"serviceTarget\":\"https://service.example/api\",\"promptAgentId\":\"render-agent\"}";

    validation.validate(plan(List.of(), List.of(plugin(PLUGIN_ID, values))));

    verify(pluginHttpClient).validate(URI.create("https://service.example/api"));
    assertEquals(values, plugin.lastOutboundValuesJson());
  }

  @Test
  void preservesPolicyFailuresAndRejectsInvalidOrNonPortablePluginDestinations() throws Exception {
    // Policy failures remain intact; invalid declarations and non-portable URIs fail safely.
    ConfigSyncFixtures.AgentDependencyPlugin plugin =
        new ConfigSyncFixtures.AgentDependencyPlugin(PLUGIN_ID);
    ConfigSyncOutboundValidation validation = validation("", plugin);
    doThrow(new PluginHttpClient.DestinationException("blocked"))
        .when(pluginHttpClient)
        .validate(URI.create("https://blocked.example"));
    DomainException denied =
        assertThrows(
            DomainException.class,
            () ->
                validation.validate(
                    plan(
                        List.of(),
                        List.of(
                            plugin(
                                PLUGIN_ID, "{\"serviceTarget\":\"https://blocked.example\"}")))));
    assertTrue(denied.getMessage().contains(PLUGIN_ID + ": blocked"));

    DomainException nonPortable =
        assertThrows(
            DomainException.class,
            () ->
                validation.validate(
                    plan(
                        List.of(),
                        List.of(
                            plugin(
                                PLUGIN_ID,
                                "{\"serviceTarget\":\"https://service.example?token=x\"}")))));
    assertTrue(nonPortable.getMessage().contains("non-portable URL"));
    assertThrows(
        DomainException.class,
        () ->
            validation.validate(
                plan(
                    List.of(),
                    List.of(plugin(PLUGIN_ID, "{\"serviceTarget\":\"file:///tmp/config\"}")))));
    DomainException invalid =
        assertThrows(
            DomainException.class,
            () ->
                validation.validate(
                    plan(
                        List.of(),
                        List.of(plugin(PLUGIN_ID, "{\"serviceTarget\":\"http://[\"}")))));
    assertTrue(invalid.getMessage().contains("plugins entry is invalid: " + PLUGIN_ID));
    verify(pluginHttpClient, never()).validate(URI.create("https://service.example?token=x"));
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

  private ConfigSyncOutboundValidation validation(String allowlist, Plugin... plugins) {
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
    return new ConfigSyncOutboundValidation(
        new SystemSettingsSnapshot(settings),
        ConfigSyncFixtures.registry(plugins),
        pluginHttpClient);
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

  private static ConfigSyncPlan.PluginImport plugin(String pluginId, String valuesJson) {
    return new ConfigSyncPlan.PluginImport(pluginId, 1L, valuesJson);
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
