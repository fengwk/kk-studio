package fun.fengwk.kkstudio.platform.configsync;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog.Discovery;
import fun.fengwk.kkstudio.platform.configsync.BuiltinConfigSyncAdapter.VariantIssue;
import fun.fengwk.kkstudio.platform.configsync.ConfigSyncParser.AgentSpec;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncKind;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncRef;
import fun.fengwk.kkstudio.platform.configsync.dto.ConfigSyncSkipped;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Agent 可用池的不动点判定：依赖模型、Subagent 与运行时工具目录；缺失技能不影响 Agent 可用。 */
final class ConfigSyncAgentPlanning {

  private static final String RESOURCE = "config_sync";

  List<AgentSpec> plan(
      List<AgentSpec> candidates,
      ConfigSyncSnapshot snapshot,
      Set<String> availableModelKeys,
      Set<String> availableEnvironmentNames,
      HarnessCatalog toolCatalog,
      Discovery directTools,
      List<ConfigSyncSkipped> skipped,
      List<ConfigSyncRef> imported) {
    Set<String> skippedAgents = new LinkedHashSet<>();
    ConfigSyncSkippedNames.of(skipped, ConfigSyncKind.AGENTS)
        .forEach(key -> skippedAgents.add(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, key)));
    Set<String> agentPool = new LinkedHashSet<>();
    for (var agent : snapshot.agents()) {
      if (snapshot.agentAvailable(agent)
          && !skippedAgents.contains(
              ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, snapshot.agentKey(agent)))) {
        agentPool.add(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, snapshot.agentKey(agent)));
      }
    }
    candidates.forEach(
        spec -> agentPool.add(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, spec.key())));
    AgentDependencies dependencies =
        new AgentDependencies(
            availableModelKeys, availableEnvironmentNames, toolCatalog, directTools);
    boolean agentPoolChanged = true;
    while (agentPoolChanged) {
      agentPoolChanged = false;
      for (AgentSpec spec : candidates) {
        if (agentPool.contains(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, spec.key()))
            && dependencies.unsatisfiedReason(agentPool, spec) != null) {
          agentPool.remove(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, spec.key()));
          agentPoolChanged = true;
        }
      }
    }
    List<AgentSpec> agents = new ArrayList<>();
    for (AgentSpec spec : candidates) {
      if (agentPool.contains(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, spec.key()))) {
        agents.add(keepAvailableSkills(spec, snapshot.skillNames(), skipped));
        imported.add(ConfigSyncRefs.ref(ConfigSyncKind.AGENTS, spec.key()));
      } else {
        skipped.add(
            new ConfigSyncSkipped(
                ConfigSyncKind.AGENTS,
                spec.key(),
                dependencies.unsatisfiedReason(agentPool, spec)));
      }
    }
    return agents;
  }

  /** 技能库缺少的技能逐个列入 skip，Agent 仍带着其余技能导入。 */
  private static AgentSpec keepAvailableSkills(
      AgentSpec spec, Set<String> library, List<ConfigSyncSkipped> skipped) {
    List<String> available = new ArrayList<>();
    for (String skill : spec.skillNames()) {
      if (library.contains(skill)) {
        available.add(skill);
      } else {
        skipped.add(
            new ConfigSyncSkipped(ConfigSyncKind.AGENTS, spec.key(), "missing skill: " + skill));
      }
    }
    return spec.withSkillNames(available);
  }

  static void rejectUnknownModelVariants(
      List<AgentSpec> agents,
      Map<String, ConfigSyncModelPlanning.ModelAvailability> availableModels) {
    for (AgentSpec spec : agents) {
      var selection = spec.builtinModel();
      if (selection == null) {
        continue;
      }
      ConfigSyncModelPlanning.ModelAvailability model = availableModels.get(selection.modelName());
      if (model == null) {
        continue;
      }
      VariantIssue issue =
          BuiltinConfigSyncAdapter.variantIssue(selection, model.kind(), model.config());
      if (issue == VariantIssue.GROUP_VARIANT) {
        throw DomainException.validation(
            RESOURCE, "agent references a model group with variant: " + spec.key());
      }
      if (issue == VariantIssue.UNKNOWN_VARIANT) {
        throw DomainException.validation(
            RESOURCE, "agent references unknown model variant: " + spec.key());
      }
    }
  }

  private record AgentDependencies(
      Set<String> availableModelKeys,
      Set<String> availableEnvironmentNames,
      HarnessCatalog toolCatalog,
      Discovery directTools) {

    String unsatisfiedReason(Set<String> agentPool, AgentSpec spec) {
      var selection = spec.builtinModel();
      String modelKey = selection == null ? null : selection.modelName();
      if (modelKey != null && !availableModelKeys.contains(modelKey)) {
        return "missing model: " + modelKey;
      }
      if ("local".equals(spec.properties().getDriver())) {
        String environmentName = spec.environmentName();
        if (environmentName == null || !availableEnvironmentNames.contains(environmentName)) {
          return "missing environment: " + environmentName;
        }
      }
      for (String subagent : spec.subagentNames()) {
        if (!agentPool.contains(ConfigSyncRefs.nameKey(ConfigSyncKind.AGENTS, subagent))) {
          return "missing subagent: " + subagent;
        }
      }
      if (spec.properties().getTools() != null) {
        for (String tool : spec.properties().getTools()) {
          if (directTools.conflicts().contains(tool)) {
            return "ambiguous direct agent tool: " + tool;
          }
          if (!toolAvailable(tool)) {
            return "unsupported or unknown agent tool: " + tool;
          }
        }
      }
      return null;
    }

    private boolean toolAvailable(String toolName) {
      return toolCatalog
          .findTool(toolName)
          .map(contribution -> contribution.definition().visibility() == ToolVisibility.SELECTABLE)
          .orElseGet(() -> directTools.tools().containsKey(toolName));
    }
  }
}
