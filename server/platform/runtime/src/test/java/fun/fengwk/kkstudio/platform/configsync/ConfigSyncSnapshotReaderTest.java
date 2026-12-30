package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.environment;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.skill.SkillPackageService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository.Selection;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;

import java.util.List;
import java.util.Map;

/**
 * Verify that the personal snapshot contains only owner facts and portable Environment projections.
 */
class ConfigSyncSnapshotReaderTest {

  private static final String PLUGIN_VALUES = "{\"label\":\"example\"}";

  private final ProviderRepository providerRepository = mock(ProviderRepository.class);
  private final ModelRepository modelRepository = mock(ModelRepository.class);
  private final AgentRepository agentRepository = mock(AgentRepository.class);
  private final EnvironmentRepository environmentRepository = mock(EnvironmentRepository.class);
  private final PluginConfigurationRepository pluginConfigurationRepository =
      mock(PluginConfigurationRepository.class);

  private final ConfigSyncSnapshotReader reader =
      new ConfigSyncSnapshotReader(
          providerRepository,
          modelRepository,
          agentRepository,
          environmentRepository,
          pluginConfigurationRepository,
          ConfigSyncFixtures.registry(
              new ConfigSyncFixtures.LabelPlugin("acme.plugin"),
              new ConfigSyncFixtures.LabelPlugin("beta.plugin")),
          mock(McpServerService.class),
          mock(SkillPackageService.class));

  private void stubEmptyOwnerFacts() {
    when(providerRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(modelRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(agentRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(environmentRepository.listIncludingDeleted(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of());
    when(pluginConfigurationRepository.findAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of());
  }

  @Test
  void readsOwnerFactsAndRemovesEnvironmentTokenHash() {
    var ownerProvider = provider("p");
    var ownerModel = model("p", "m");
    var ownerEnvironment = environment("env");
    when(environmentRepository.selectedNames(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(Map.of(ownerEnvironment.getId(), new Selection(List.of("tools"), List.of())));
    when(providerRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of(ownerProvider));
    when(modelRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of(ownerModel));
    when(agentRepository.listAll(ConfigSyncFixtures.OWNER_USER_ID)).thenReturn(List.of());
    when(environmentRepository.listIncludingDeleted(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of(ownerEnvironment));
    when(pluginConfigurationRepository.findAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of());

    ConfigSyncSnapshot snapshot = reader.read(ConfigSyncFixtures.OWNER_USER_ID);

    assertEquals(List.of(ownerProvider), snapshot.providers());
    assertEquals(List.of(ownerModel), snapshot.models());
    assertEquals(List.of(ownerEnvironment), snapshot.environments());
    assertEquals(List.of("tools"), snapshot.selection(ownerEnvironment).mcpServerNames());
    assertNull(snapshot.environments().getFirst().getRegistrationTokenHash());
    assertTrue(snapshot.agents().isEmpty());
    assertTrue(snapshot.plugins().isEmpty());
  }

  @Test
  void includesOnlyInstalledPluginRowsInStableOrder() {
    stubEmptyOwnerFacts();
    PluginConfigurationRow beta = ConfigSyncFixtures.pluginRow("beta.plugin", 2L, PLUGIN_VALUES);
    PluginConfigurationRow acme = ConfigSyncFixtures.pluginRow("acme.plugin", 7L, PLUGIN_VALUES);
    when(pluginConfigurationRepository.findAll(ConfigSyncFixtures.OWNER_USER_ID))
        .thenReturn(List.of(beta, ConfigSyncFixtures.pluginRow("removed.plugin", 1L, "{}"), acme));

    ConfigSyncSnapshot snapshot = reader.read(ConfigSyncFixtures.OWNER_USER_ID);

    assertEquals(List.of(acme, beta), snapshot.plugins());
  }
}
