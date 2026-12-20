package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Portable plugin Agent names map to owner-local UUIDs without dropping dependency validation. */
class PluginAgentDependenciesTest {

  private static final String PLUGIN_ID = "portable.agent.plugin";
  private static final UUID OWNER_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
  private static final UUID AGENT_ID = UUID.fromString("20000000-0000-0000-0000-000000000001");
  private static final String PORTABLE_VALUES =
      "{\"promptAgentId\":\"render-agent\",\"serviceTarget\":\"https://service.example\"}";
  private static final String LOCAL_VALUES =
      "{\"promptAgentId\":\"" + AGENT_ID + "\",\"serviceTarget\":\"https://service.example\"}";

  @Test
  void exportAndImportRemapPortableNameThroughTheDeclaredUuidField() {
    // Export invokes outbound discovery on portable values, after UUID-to-Agent-name conversion.
    AgentRepository agents = mock(AgentRepository.class);
    Agent agent =
        Agent.builder()
            .id(AGENT_ID)
            .ownerUserId(OWNER_ID)
            .name("render-agent")
            .driver("builtin")
            .version(1L)
            .build();
    when(agents.getByNameForUpdate(OWNER_ID, "render-agent")).thenReturn(agent);
    ConfigSyncFixtures.AgentDependencyPlugin plugin =
        new ConfigSyncFixtures.AgentDependencyPlugin(PLUGIN_ID);
    PluginRegistry registry = ConfigSyncFixtures.registry(plugin);
    PluginAgentDependencies dependencies =
        new PluginAgentDependencies(registry, mock(PluginConfigurationRepository.class), agents);

    assertEquals(
        PORTABLE_VALUES,
        dependencies.exportPortableValues(PLUGIN_ID, 1L, LOCAL_VALUES, List.of(agent)));
    assertEquals(
        "{\"promptAgentId\":\"" + AGENT_ID + "\",\"serviceTarget\":\"https://service.example\"}",
        dependencies.importPortableValues(OWNER_ID, PLUGIN_ID, 1L, PORTABLE_VALUES));
    assertEquals(Set.of(AGENT_ID), dependencies.declaredAgentIds(PLUGIN_ID, 1L, LOCAL_VALUES));
    assertEquals(
        Set.of("render-agent"),
        dependencies.declaredPortableAgentNames(PLUGIN_ID, 1L, PORTABLE_VALUES));

    ConfigSyncYaml yaml = new ConfigSyncYaml();
    ConfigSyncExporter exporter =
        new ConfigSyncExporter(
            ConfigSyncFixtures.PROVIDER_CONFIG_CODEC,
            ConfigSyncFixtures.MODEL_CONFIG_PARSER,
            ConfigSyncFixtures.GROUP_CONFIG_CODEC,
            yaml,
            dependencies,
            registry);
    ConfigSyncSnapshot snapshot =
        new ConfigSyncSnapshot(
            List.of(),
            List.of(),
            List.of(agent),
            List.of(),
            List.of(ConfigSyncFixtures.pluginRow(PLUGIN_ID, 1L, LOCAL_VALUES)));

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> plugins =
        (List<Map<String, Object>>)
            yaml.parse(
                    exporter.export(
                        snapshot, List.of(new ConfigSyncRef(ConfigSyncKind.PLUGINS, PLUGIN_ID))))
                .get("plugins");
    assertEquals(PORTABLE_VALUES, plugins.getFirst().get("valuesJson"));
    assertEquals(PORTABLE_VALUES, plugin.lastOutboundValuesJson());
  }
}
