package fun.fengwk.kkstudio.platform.pluginhost.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthHandler;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialRefresher;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.PluginProperties;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshService;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 登录与刷新对同一份凭据材料给出一致的可用性结论。 */
class PluginCredentialUsabilityConsistencyTest {

  private static final String PLUGIN_ID = "deeplink.plugin";
  private static final UUID OWNER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");
  private static final String PAYLOAD = "{\"token\":\"synthetic\"}";

  @Test
  void overdueNextRefreshMaterialIsRejectedByBothLoginAndRefresh() {
    PluginCredentialMaterial material =
        new PluginCredentialMaterial("CN", NOW.plusSeconds(3600), NOW.minusSeconds(30), PAYLOAD);
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    Plugin plugin = new DeepLinkPlugin(material);
    PluginRegistry registry = new PluginRegistry(List.of(plugin));

    PluginConfigurationRepository configurations = mock(PluginConfigurationRepository.class);
    PluginCredentialRepository loginCredentials = mock(PluginCredentialRepository.class);
    PluginConfigurationService configurationService = mock(PluginConfigurationService.class);
    PluginAuthAttemptRow claim = new PluginAuthAttemptRow(OWNER, PLUGIN_ID, "hash", 1L, "CN");
    String handle = PluginAuthNonce.issue();
    when(configurationService.claimAuth(OWNER, PLUGIN_ID, PluginAuthNonce.hash(handle)))
        .thenReturn(claim);

    PluginCatalogRuntime catalogRuntime =
        new PluginCatalogRuntime(
            registry,
            configurations,
            (owner, p, config) ->
                new PluginContext(
                    mock(PluginCredentialAccess.class), mock(PluginResourceGateway.class)),
            4,
            Duration.ofMinutes(1),
            clock);
    try {
      PluginManagementService loginService =
          new PluginManagementService(
              registry,
              catalogRuntime,
              configurations,
              loginCredentials,
              configurationService,
              mock(PluginHttpClient.class),
              clock);

      assertThrows(
          DomainException.class,
          () -> loginService.completeAuth(OWNER, PLUGIN_ID, handle, "app://callback"));
      verify(configurationService, never()).completeAuth(any(), any());
    } finally {
      catalogRuntime.close();
    }

    PluginCredentialRepository refreshRepository = mock(PluginCredentialRepository.class);
    PluginCredentialRow row =
        new PluginCredentialRow(
            OWNER,
            UUID.randomUUID(),
            PLUGIN_ID,
            "{\"token\":\"old\"}",
            "CN",
            NOW.plusSeconds(120),
            NOW.plusSeconds(60),
            PluginCredentialStatus.CONNECTED,
            null,
            null,
            UUID.randomUUID(),
            NOW.plusSeconds(300),
            4L);
    when(refreshRepository.claimDue(eq(List.of(PLUGIN_ID)), any(), any(UUID.class)))
        .thenReturn(Optional.of(row), Optional.empty());
    when(refreshRepository.ownsUnexpiredLease(row)).thenReturn(true);
    when(refreshRepository.finalizeFailure(any(), any(), any(), anyString())).thenReturn(true);
    PluginCredentialRefreshService refreshService =
        new PluginCredentialRefreshService(
            registry, refreshRepository, new PluginProperties(), clock);

    refreshService.refreshOnce();

    verify(refreshRepository, never())
        .finalizeSuccess(any(), anyString(), anyString(), any(), any(), any());
    verify(refreshRepository)
        .finalizeFailure(
            eq(row),
            eq(PluginCredentialStatus.REFRESH_FAILED),
            any(),
            eq("plugin credential renewal returned an unusable credential"));
  }

  private static final class DeepLinkPlugin implements Plugin {
    private final PluginCredentialMaterial material;

    DeepLinkPlugin(PluginCredentialMaterial material) {
      this.material = material;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "DeepLink", "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.EMPTY_SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.DeepLink(List.of("CN", "US"));
    }

    @Override
    public Optional<PluginAuthHandler> authHandler() {
      PluginAuthHandler handler = mock(PluginAuthHandler.class);
      when(handler.complete(anyString())).thenReturn(material);
      return Optional.of(handler);
    }

    @Override
    public Optional<PluginCredentialRefresher> refresher() {
      return Optional.of(snapshot -> material);
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }
  }
}
