package fun.fengwk.kkstudio.platform.configsync;

import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.agent;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.environment;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.model;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.provider;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshot;
import static fun.fengwk.kkstudio.platform.configsync.ConfigSyncFixtures.snapshotWithPlugins;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;

import java.util.List;

/** 测试意图：锁定依赖图的一次性构图、传递闭包去重与循环终止，以及导出的严格校验（空选择/未知引用/缺失依赖都必须拒绝，不产出不完整包）。 */
class ConfigSyncGraphTest {

  private final ConfigSyncGraph graph = new ConfigSyncGraph(ConfigSyncFixtures.GROUP_CONFIG_CODEC);

  private ConfigSyncSnapshot richSnapshot() {
    return snapshot(
        List.of(provider("p")),
        List.of(model("p", "m")),
        List.of(agent("a", "m", List.of(), List.of("b")), agent("b", "m", List.of(), List.of("a"))),
        List.of(environment("env")));
  }

  @Test
  void existingRefsCoversSupportedCategories() {
    List<ConfigSyncRef> refs = graph.existingRefs(richSnapshot());
    assertTrue(refs.contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(refs.contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(refs.contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
    assertTrue(refs.contains(new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "env")));
  }

  @Test
  void closureTraversesModelAndSubagentDependencies() {
    ConfigSyncSnapshot snapshot = richSnapshot();
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncRef> closure =
        graph.closure(prepared, new ConfigSyncRef(ConfigSyncKind.AGENTS, "a"));

    assertTrue(closure.contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertTrue(closure.contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
    assertTrue(closure.contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "b")));
    // 闭包不含自身，也不反向扩展 Environment。
    assertFalse(closure.contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
    assertFalse(closure.contains(new ConfigSyncRef(ConfigSyncKind.ENVIRONMENTS, "env")));
  }

  /** Local Agents do not carry Catalog model or Provider dependencies. */
  @Test
  void localAgentDoesNotCreateCatalogModelDependency() {
    Agent external =
        Agent.builder()
            .name("external")
            .config(new AgentConfig.Local(null, "claude", "sonnet", null, null, List.of()))
            .build();
    ConfigSyncSnapshot snapshot =
        snapshot(List.of(provider("p")), List.of(model("p", "m")), List.of(external), List.of());
    List<ConfigSyncRef> closure =
        graph.closure(graph.graph(snapshot), new ConfigSyncRef(ConfigSyncKind.AGENTS, "external"));

    assertFalse(closure.contains(new ConfigSyncRef(ConfigSyncKind.MODELS, "m")));
    assertFalse(closure.contains(new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p")));
  }

  @Test
  void closureTerminatesOnMutuallyReferencingAgents() {
    ConfigSyncSnapshot snapshot = richSnapshot();
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);
    List<ConfigSyncRef> closure =
        graph.closure(prepared, new ConfigSyncRef(ConfigSyncKind.AGENTS, "a"));

    assertEquals(1, closure.stream().filter(ref -> ref.getName().equals("b")).count());
    assertFalse(closure.contains(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a")));
  }

  @Test
  void expandRejectsEmptySelection() {
    ConfigSyncGraph.Graph prepared = graph.graph(richSnapshot());
    assertThrows(DomainException.class, () -> graph.expand(prepared, List.of()));
    assertThrows(DomainException.class, () -> graph.expand(prepared, null));
  }

  @Test
  void expandRejectsUnknownReference() {
    ConfigSyncGraph.Graph prepared = graph.graph(richSnapshot());
    assertThrows(
        DomainException.class,
        () -> graph.expand(prepared, List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "missing"))));
  }

  @Test
  void expandExpandsClosureAndDeduplicates() {
    var prepared = Mockito.spy(graph.graph(richSnapshot()));
    var a = new ConfigSyncRef(ConfigSyncKind.AGENTS, "a");
    var b = new ConfigSyncRef(ConfigSyncKind.AGENTS, "b");
    var model = new ConfigSyncRef(ConfigSyncKind.MODELS, "m");
    var provider = new ConfigSyncRef(ConfigSyncKind.PROVIDERS, "p");
    assertEquals(List.of(a, model, b, provider), graph.expand(prepared, List.of(a, b)));
    Mockito.verify(prepared, Mockito.atMostOnce()).exportableRefs();
  }

  /** subagent 不在快照中即视为缺失依赖，导出必须拒绝。 */
  @Test
  void missingSubagentRejectsExport() {
    ConfigSyncSnapshot snapshot =
        snapshotWithPlugins(
            List.of(provider("p")),
            List.of(model("p", "m")),
            List.of(agent("a", "m", List.of(), List.of("ghost"))),
            List.of(),
            List.of());
    ConfigSyncGraph.Graph prepared = graph.graph(snapshot);

    assertThrows(
        DomainException.class,
        () -> graph.expand(prepared, List.of(new ConfigSyncRef(ConfigSyncKind.AGENTS, "a"))));
  }
}
