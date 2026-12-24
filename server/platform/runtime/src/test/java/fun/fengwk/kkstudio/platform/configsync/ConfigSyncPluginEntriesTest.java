package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.AgentDependencyPlugin;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.AgentSpec;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.PluginSpec;

import java.util.List;

/** 插件配置只写 Agent 名称时，按同一文件中的 Agent 声明补全所在环境；不能唯一确定时拒绝导入。 */
class ConfigSyncPluginEntriesTest {
  private static final String PLUGIN = "agent.dependent";
  private final ConfigSyncPluginEntries entries =
      new ConfigSyncPluginEntries(ConfigSyncFixtures.registry(new AgentDependencyPlugin(PLUGIN)));

  @Test
  void bareNameOfALocalAgentGainsItsEnvironment() {
    JsonNode reference = resolve("coder", agent("coder", "archlinux"), agent("writer", null));
    assertEquals("coder", reference.path("name").asString());
    assertEquals("archlinux", reference.path("environment").asString());
  }

  @Test
  void bareNamePrefersTheBuiltinAgentAndKeepsUndeclaredNames() {
    assertEquals(
        "coder", resolve("coder", agent("coder", "archlinux"), agent("coder", null)).asString());
    assertEquals("missing", resolve("missing", agent("coder", "archlinux")).asString());
  }

  @Test
  void ambiguousBareNameIsRejected() {
    assertThrows(
        DomainException.class,
        () -> resolve("coder", agent("coder", "archlinux"), agent("coder", "mi-ubuntu")));
  }

  @Test
  void filesWithoutLocalAgentsAreLeftUntouched() {
    var plugins = List.of(spec("coder"));
    assertSame(plugins, entries.resolveAgentReferences(plugins, List.of(agent("coder", null))));
  }

  private JsonNode resolve(String name, AgentSpec... agents) {
    var resolved = entries.resolveAgentReferences(List.of(spec(name)), List.of(agents)).getFirst();
    assertEquals(PLUGIN, resolved.pluginId());
    return JsonValues.readTree(resolved.valuesJson()).path(AgentDependencyPlugin.AGENT_FIELD);
  }

  private static PluginSpec spec(String agent) {
    return new PluginSpec(
        PLUGIN, "{\"" + AgentDependencyPlugin.AGENT_FIELD + "\":\"" + agent + "\"}");
  }

  private static AgentSpec agent(String name, String environment) {
    return new AgentSpec(name, null, null, List.of(), List.of(), environment);
  }
}
