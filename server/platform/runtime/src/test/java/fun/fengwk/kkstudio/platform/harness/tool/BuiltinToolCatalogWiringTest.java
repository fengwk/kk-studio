package fun.fengwk.kkstudio.platform.harness.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.BooleanSchema;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.spi.ToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolCatalogEntryDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolCatalogQueryService;
import fun.fengwk.kkstudio.platform.harness.model.ProviderResourceMaterializer;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.HarnessPostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.ToolExecutionGateway;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginMcpServer;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 验证固定 {@link HarnessCatalog} 及其资源组件各装配一次。 */
@Import(BuiltinToolCatalogWiringTest.PluginTestConfiguration.class)
class BuiltinToolCatalogWiringTest extends HarnessPostgresSpringTestSupport {

  private static final Long ACTOR = 6001L;
  private static final Long OTHER = 6002L;
  private static final String PLUGIN = "catalog-fixture";
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PluginConfigurationRepository configs;
  @Autowired private ToolCatalogQueryService toolCatalog;

  @Autowired private HarnessCatalog harnessCatalog;
  @Autowired private ApplicationContext context;

  @Test
  void componentScanWiresSingleCatalogAndResourceBeansExactlyOnce() {
    assertEquals(1, context.getBeansOfType(ProviderResourceMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(ToolResultHistoryMaterializer.class).size());
    assertEquals(1, context.getBeansOfType(HarnessCatalog.class).size());
    assertEquals(1, context.getBeansOfType(ToolExecutionGateway.class).size());
    assertTrue(harnessCatalog.findTool(BuiltinTools.READ).isPresent());
    assertTrue(harnessCatalog.findTool(BuiltinTools.TASK).isPresent());
  }

  @Test
  void catalogProjectsOnlyActorsEnabledDirectToolsFromCommittedConfiguration() {
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        ACTOR,
        "catalog-actor");
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        OTHER,
        "catalog-other");
    configs.insertIfMissing(ACTOR, PLUGIN, "{\"enabled\":true}");
    List<String> fixed =
        harnessCatalog.selectableTools().stream()
            .map(tool -> tool.definition().descriptor().name())
            .toList();
    assertEquals(fixed, names(OTHER));
    var entries = toolCatalog.listTools(ACTOR);
    assertEquals(
        fixed,
        entries.subList(0, fixed.size()).stream().map(ToolCatalogEntryDTO::getName).toList());
    assertEquals(1 + fixed.size(), entries.size());
    assertEquals("catalog_direct", entries.getLast().getName());
    assertEquals("Direct catalog fixture", entries.getLast().getDescription());
    assertTrue(configs.update(ACTOR, PLUGIN, 1L, "{\"enabled\":false}"));
    assertEquals(fixed, names(ACTOR));
  }

  private List<String> names(Long actor) {
    return toolCatalog.listTools(actor).stream().map(ToolCatalogEntryDTO::getName).toList();
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class PluginTestConfiguration {
    @Bean
    @Primary
    PluginCatalogRuntime livePluginCatalog(
        PluginRegistry registry,
        PluginConfigurationRepository configs,
        PluginContextFactory contexts) {
      return new PluginCatalogRuntime(
          registry, configs, contexts::create, 8, Duration.ofMinutes(1), Clock.systemUTC());
    }

    @Bean
    Plugin catalogPlugin() {
      Plugin plugin = mock(Plugin.class);
      when(plugin.descriptor())
          .thenReturn(new PluginDescriptor(PLUGIN, "Catalog fixture", "1.0.0"));
      when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
      when(plugin.configurationSchema())
          .thenReturn(
              new PluginConfigSchema(
                  new InputSchema(
                      null, Map.of("enabled", new BooleanSchema(null)), Set.of(), false),
                  "{\"enabled\":false}",
                  Map.of()));
      var direct = mock(PluginTool.class);
      var nested = mock(PluginTool.class);
      var schema = new InputSchema(null, Map.of(), Set.of(), false);
      when(direct.definition())
          .thenReturn(
              new PluginTool.Definition("catalog_direct", "Direct catalog fixture", schema));
      when(nested.definition())
          .thenReturn(new PluginTool.Definition("legacy_plugin_tool", "MCP only", schema));
      var mcp = mock(PluginMcpServer.class);
      when(mcp.description()).thenReturn("MCP fixture");
      when(mcp.tools()).thenReturn(List.of(nested));
      when(plugin.configure(any(), any()))
          .thenAnswer(
              call -> {
                PluginConfig config = call.getArgument(0);
                var instance = mock(PluginInstance.class);
                if (JsonValues.readTree(config.valuesJson()).path("enabled").asBoolean()) {
                  when(instance.capabilities()).thenReturn(List.of(direct, mcp));
                }
                return instance;
              });
      return plugin;
    }
  }
}
