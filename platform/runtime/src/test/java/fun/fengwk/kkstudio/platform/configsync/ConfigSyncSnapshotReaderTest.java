package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.environment;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.settings;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsRepository;

import java.util.List;

/**
 * Tests snapshot composition and that only installed plugins' current configuration is included.
 */
class ConfigSyncSnapshotReaderTest {

  private static final String PLUGIN_VALUES = "{\"promptAgentName\":\"h3-agent\"}";

  private final ProviderRepository providerRepository = mock(ProviderRepository.class);
  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final AgentRepository definitionRepository = mock(AgentRepository.class);
  private final EnvironmentRepository environmentRepository = mock(EnvironmentRepository.class);
  private final SystemSettingsRepository systemSettingsRepository =
      mock(SystemSettingsRepository.class);
  private final PluginConfigurationRepository pluginConfigurationRepository =
      mock(PluginConfigurationRepository.class);

  private final ConfigSyncSnapshotReader reader =
      new ConfigSyncSnapshotReader(
          providerRepository,
          modelRepository,
          definitionRepository,
          environmentRepository,
          systemSettingsRepository,
          pluginConfigurationRepository,
          ConfigSyncFixtures.registry(
              new ConfigSyncFixtures.AgentDependencyPlugin("acme.plugin"),
              new ConfigSyncFixtures.AgentDependencyPlugin("beta.plugin")));

  private void stubBaseFacts() {
    when(definitionRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(environmentRepository.listAll()).thenReturn(List.of());
    when(providerRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(modelRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
  }

  @Test
  void readsConfiguredCategories() {
    var provider = provider("p");
    var model = model("p", "m");
    var environment = environment("env");
    var settings = settings(3L);
    when(systemSettingsRepository.get()).thenReturn(settings);
    when(providerRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of(provider));
    when(modelRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of(model));
    when(definitionRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(environmentRepository.listAll()).thenReturn(List.of(environment));

    ConfigSyncSnapshot snapshot = reader.read(ConfigSyncFixtures.OWNER_USER_ID);

    assertSame(settings, snapshot.settings());
    assertEquals(List.of(provider), snapshot.providers());
    assertEquals(List.of(model), snapshot.models());
    assertEquals(List.of(environment), snapshot.environments());
    assertTrue(snapshot.agents().isEmpty());
    assertTrue(snapshot.plugins().isEmpty());
  }

  @Test
  void readsCurrentConfigurationOfInstalledPluginsOnly() {
    stubBaseFacts();
    when(systemSettingsRepository.get()).thenReturn(settings(1L));
    PluginConfigurationRow beta = ConfigSyncFixtures.pluginRow("beta.plugin", 2L, PLUGIN_VALUES);
    PluginConfigurationRow acme = ConfigSyncFixtures.pluginRow("acme.plugin", 7L, PLUGIN_VALUES);
    when(pluginConfigurationRepository.findAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of(beta, ConfigSyncFixtures.pluginRow("removed.plugin", 1L, "{}"), acme));

    ConfigSyncSnapshot snapshot = reader.read(ConfigSyncFixtures.OWNER_USER_ID);

    assertEquals(List.of(acme, beta), snapshot.plugins());
  }

  @Test
  void missingSettingsRowIsAResourceError() {
    when(systemSettingsRepository.get()).thenReturn(null);
    assertThrows(DomainException.class, () -> reader.read(ConfigSyncFixtures.OWNER_USER_ID));
  }
}
