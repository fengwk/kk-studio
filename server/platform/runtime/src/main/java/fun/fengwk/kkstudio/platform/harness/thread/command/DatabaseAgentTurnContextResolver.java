package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptInput;
import fun.fengwk.kkstudio.platform.harness.task.AgentTools;
import fun.fengwk.kkstudio.platform.harness.task.CollaborationContext;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;
import fun.fengwk.kkstudio.platform.harness.task.SystemSection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Builtin planning context: current Agent runtime, placement Environment, Subagent bindings, tool
 * bindings and current system sections. Host-only sections come from the current input's
 * preparation or from the same execution's latest SYSTEM context for later model calls.
 */
@Component
public final class DatabaseAgentTurnContextResolver {

  private final RuntimeToolCatalogSource toolCatalogSource;
  private final AgentPromptComposer promptComposer;
  private final EnvironmentRepository environments;

  public DatabaseAgentTurnContextResolver(
      RuntimeToolCatalogSource toolCatalogSource,
      AgentPromptComposer promptComposer,
      EnvironmentRepository environments) {
    this.toolCatalogSource = Objects.requireNonNull(toolCatalogSource, "toolCatalogSource");
    this.promptComposer = Objects.requireNonNull(promptComposer, "promptComposer");
    this.environments = Objects.requireNonNull(environments, "environments");
  }

  public AgentTurnContext resolve(
      UUID threadId,
      UUID rootSessionId,
      EntryPath requestPath,
      TurnIdentity identity,
      AgentRuntime runtime,
      String preparationJson) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(rootSessionId, "rootSessionId");
    Objects.requireNonNull(requestPath, "requestPath");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(runtime, "runtime");
    if (!runtime.agentId().equals(identity.agent().agentId())
        || !runtime.ownerId().equals(identity.agent().ownerId())
        || !runtime.driverId().equals(identity.agent().driverId())) {
      throw rejection("current Agent does not match the turn identity");
    }
    Agent agent = runtime.agent();
    TurnIdentity.Placement placement = identity.placement();
    List<SubagentBinding> subagentBindings = subagents(runtime, placement);
    AgentConfigDTO agentConfig = agentConfig(agent, subagentBindings, placement);
    BuiltinPreparation prepared = builtinPreparation(preparationJson);
    CurrentEnvironmentContext environment = environment(placement, prepared);
    if (placement != null
        && (prepared == null
            || !EnvironmentId.of(placement.environmentId())
                .equals(prepared.collaboration().environment().environmentId()))) {
      prepared = null;
    }
    CollaborationContext collaboration =
        prepared == null
            ? CollaborationContext.internal(rootSessionId, threadId)
            : forPlanThread(prepared.collaboration(), threadId, environment, placement.cwd());
    HostAgentContext hostContext = prepared == null ? HostAgentContext.EMPTY : prepared.host();
    List<ToolBinding> toolBindings = planTools(agentConfig, environment, placement);
    Map<String, String> systemSections =
        composeSections(
            agent,
            toolBindings,
            subagentBindings,
            collaboration,
            hostContext,
            requestPath,
            prepared != null);
    return new AgentTurnContext(
        agent,
        agentConfig,
        environment,
        subagentBindings,
        toolBindings,
        String.join("\n\n", systemSections.values()),
        systemSections);
  }

  private CurrentEnvironmentContext environment(
      TurnIdentity.Placement placement, BuiltinPreparation prepared) {
    if (placement == null) {
      return CurrentEnvironmentContext.none();
    }
    Environment environment = environments.getById(placement.environmentId());
    if (environment == null) {
      throw rejection("placement environment is unavailable");
    }
    CurrentEnvironmentContext selected =
        new CurrentEnvironmentContext(
            EnvironmentId.of(placement.environmentId()),
            environment.getName(),
            null,
            null,
            null,
            null,
            null);
    if (prepared == null) {
      return selected;
    }
    CurrentEnvironmentContext previous = prepared.collaboration().environment();
    if (!selected.environmentId().equals(previous.environmentId())) {
      return selected;
    }
    return new CurrentEnvironmentContext(
        selected.environmentId(),
        selected.environmentName(),
        previous.operatingSystem(),
        previous.userName(),
        previous.homeDirectory(),
        previous.tempDirectory(),
        previous.note());
  }

  private Map<String, String> composeSections(
      Agent agent,
      List<ToolBinding> toolBindings,
      List<SubagentBinding> subagents,
      CollaborationContext collaboration,
      HostAgentContext hostContext,
      EntryPath requestPath,
      boolean freshHost) {
    Map<String, String> fresh =
        promptComposer.composeSections(
            new AgentPromptInput(
                agent.systemPrompt(),
                toolBindings.stream().map(binding -> binding.descriptor().name()).toList(),
                subagents,
                collaboration,
                hostContext));
    if (freshHost) {
      return fresh;
    }
    Map<String, String> sections = new LinkedHashMap<>(fresh);
    Map<String, String> existing =
        requestPath.systemContext().map(SystemContext::sections).orElse(null);
    if (existing != null) {
      putIfPresent(sections, existing, SystemSection.COLLABORATION);
      putIfPresent(sections, existing, SystemSection.HOST_RULES);
      boolean shell =
          toolBindings.stream()
              .anyMatch(binding -> AgentTools.SHELL.equals(binding.descriptor().name()));
      boolean read =
          toolBindings.stream().anyMatch(binding -> "read".equals(binding.descriptor().name()));
      if (shell && existing.containsKey(SystemSection.CLI.key())) {
        sections.put(SystemSection.CLI.key(), existing.get(SystemSection.CLI.key()));
      } else if (!shell) {
        sections.remove(SystemSection.CLI.key());
      }
      if (read && existing.containsKey(SystemSection.SKILLS.key())) {
        sections.put(SystemSection.SKILLS.key(), existing.get(SystemSection.SKILLS.key()));
      } else if (!read) {
        sections.remove(SystemSection.SKILLS.key());
      }
    }
    return sections;
  }

  private static void putIfPresent(
      Map<String, String> target, Map<String, String> existing, SystemSection section) {
    String key = section.key();
    if (existing.containsKey(key)) {
      target.put(key, existing.get(key));
    }
  }

  private record BuiltinPreparation(CollaborationContext collaboration, HostAgentContext host) {}

  private static BuiltinPreparation builtinPreparation(String preparationJson) {
    if (preparationJson == null) {
      return null;
    }
    JsonNode root;
    try {
      root = HarnessJson.STRICT_DECIMAL.readTree(preparationJson);
    } catch (RuntimeException invalid) {
      throw rejection("turn preparation is invalid");
    }
    if (root == null || !root.isObject()) {
      throw rejection("turn preparation is invalid");
    }
    JsonNode builtin = root.get("builtin");
    if (builtin == null) {
      return null;
    }
    if (!builtin.isObject()
        || !builtin.has("collaboration")
        || !builtin.has("host")
        || !builtin.get("collaboration").isObject()
        || !builtin.get("host").isObject()) {
      throw rejection("turn preparation host context is invalid");
    }
    try {
      CollaborationContext collaboration =
          HarnessJson.STRICT_DECIMAL.treeToValue(
              builtin.get("collaboration"), CollaborationContext.class);
      HostAgentContext host =
          HarnessJson.STRICT_DECIMAL.treeToValue(builtin.get("host"), HostAgentContext.class);
      return new BuiltinPreparation(collaboration, host);
    } catch (RuntimeException invalid) {
      throw rejection("turn preparation host context is invalid");
    }
  }

  private static CollaborationContext forPlanThread(
      CollaborationContext frozen,
      UUID threadId,
      CurrentEnvironmentContext environment,
      String cwd) {
    return new CollaborationContext(
        frozen.spaceId(),
        frozen.spaceTitle(),
        frozen.sessionId(),
        threadId,
        environment,
        frozen.architecture(),
        cwd,
        frozen.mcpServers(),
        frozen.pluginNames());
  }

  private static List<SubagentBinding> subagents(
      AgentRuntime runtime, TurnIdentity.Placement placement) {
    List<SubagentBinding> result = new ArrayList<>();
    for (var subagent : runtime.subagents()) {
      if (subagent.environmentId() == null
          || (placement != null && subagent.environmentId().equals(placement.environmentId()))) {
        result.add(
            new SubagentBinding(
                subagent.name(), subagent.description() == null ? "" : subagent.description()));
      }
    }
    return List.copyOf(result);
  }

  private static AgentConfigDTO agentConfig(
      Agent agent, List<SubagentBinding> subagents, TurnIdentity.Placement placement) {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setEnvironmentId(placement == null ? null : placement.environmentId());
    config.setTools(agent.tools());
    config.setSkills(agent.skills());
    config.setSubagents(subagents.stream().map(SubagentBinding::name).toList());
    return config;
  }

  private List<ToolBinding> planTools(
      AgentConfigDTO agentConfig,
      CurrentEnvironmentContext environment,
      TurnIdentity.Placement placement) {
    if (agentConfig.getTools().isEmpty()) {
      return List.of();
    }
    try (RuntimeToolCatalogSource.Lease lease = toolCatalogSource.acquire()) {
      return resolveTools(
          lease.catalog(), environment, placement, resolveToolNames(lease.catalog(), agentConfig));
    }
  }

  private List<String> resolveToolNames(RuntimeToolCatalog catalog, AgentConfigDTO config) {
    boolean hasSubagents = !config.getSubagents().isEmpty();
    LinkedHashSet<String> validated = new LinkedHashSet<>();
    for (String toolName : AgentTools.configured(config.getTools(), hasSubagents)) {
      if (toolName == null || toolName.isBlank()) {
        throw rejection("invalid agent tool name: " + toolName);
      }
      ToolContribution contribution = catalog.findTool(toolName).orElse(null);
      if (contribution == null) {
        throw rejection("tool not found: " + toolName);
      }
      if (contribution.definition().visibility() != ToolVisibility.SELECTABLE) {
        throw rejection("internal tool cannot be selected by an Agent: " + toolName);
      }
      if (!validated.add(toolName)) {
        throw rejection("duplicate agent tool name: " + toolName);
      }
    }
    return AgentTools.withDerived(List.copyOf(validated), hasSubagents);
  }

  private List<ToolBinding> resolveTools(
      RuntimeToolCatalog catalog,
      CurrentEnvironmentContext environment,
      TurnIdentity.Placement placement,
      List<String> toolNames) {
    List<ToolBinding> bindings = new ArrayList<>(toolNames.size());
    EnvironmentId environmentId = environment.environmentId();
    String environmentName = environment.environmentName();
    for (String toolName : toolNames) {
      ToolContribution contribution = catalog.findTool(toolName).orElse(null);
      if (contribution == null) {
        throw rejection("tool not found: " + toolName);
      }
      EnvironmentSupport environmentSupport = contribution.requirements().environmentSupport();
      ContributorBinding contributor =
          new ContributorBinding(
              contribution.id().contributorId().value(), contribution.id().localName());
      EnvironmentId boundEnvironmentId =
          environmentSupport == EnvironmentSupport.NONE ? null : environmentId;
      String boundEnvironmentName =
          environmentSupport == EnvironmentSupport.NONE ? null : environmentName;
      bindings.add(
          new ToolBinding(
              contribution.definition(),
              contributor,
              environmentSupport,
              boundEnvironmentId,
              boundEnvironmentName,
              boundEnvironmentId == null
                  ? null
                  : Objects.requireNonNull(placement, "placement").cwd()));
    }
    return List.copyOf(bindings);
  }

  private static AgentTurnContextException rejection(String message) {
    return new AgentTurnContextException(message);
  }
}
