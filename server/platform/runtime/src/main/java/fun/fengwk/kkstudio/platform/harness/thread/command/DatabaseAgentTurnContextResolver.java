package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.history.SystemContext;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.harness.tool.ToolContribution;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Builtin planning context: current Agent runtime, placement Environment, Subagent bindings, tool
 * bindings and current system sections. Host-only sections come from the current input's
 * preparation or from the same execution's latest SYSTEM context for later model calls.
 */
@Component
public final class DatabaseAgentTurnContextResolver {

  private final HarnessCatalog harnessCatalog;
  private final AgentPromptComposer promptComposer;
  private final EnvironmentRepository environments;
  private final DirectPluginToolCatalog directTools;
  private final AgentShareService shares;

  public DatabaseAgentTurnContextResolver(
      HarnessCatalog harnessCatalog,
      AgentPromptComposer promptComposer,
      EnvironmentRepository environments,
      DirectPluginToolCatalog directTools,
      AgentShareService shares) {
    this.shares = shares;
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
    this.promptComposer = Objects.requireNonNull(promptComposer, "promptComposer");
    this.environments = Objects.requireNonNull(environments, "environments");
    this.directTools = Objects.requireNonNull(directTools, "directTools");
  }

  public AgentTurnContext resolve(
      Long threadId,
      Long rootSessionId,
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
    if (!(runtime.agent().config() instanceof AgentConfig.Builtin agent)) {
      throw rejection("current Agent is not a Builtin Agent");
    }
    TurnIdentity.Placement placement = identity.placement();
    List<SubagentBinding> subagentBindings = subagents(runtime, placement);
    BuiltinPreparation prepared = builtinPreparation(preparationJson);
    CurrentEnvironmentContext environment = environment(placement, prepared);
    if (prepared != null
        && (placement == null
            || !placement
                .environmentId()
                .equals(prepared.collaboration().environment().environmentId()))) {
      prepared = null;
    }
    CollaborationContext collaboration =
        prepared == null
            ? new CollaborationContext(
                environment, null, placement == null ? null : placement.cwd())
            : new CollaborationContext(
                environment, prepared.collaboration().architecture(), placement.cwd());
    HostAgentContext hostContext = prepared == null ? HostAgentContext.EMPTY : prepared.host();
    List<ToolBinding> toolBindings =
        planTools(
            identity.actorId(), agent.tools(), !subagentBindings.isEmpty(), environment, placement);
    boolean boundShell =
        toolBindings.stream()
            .anyMatch(
                binding ->
                    BuiltinTools.SHELL.equals(binding.descriptor().name())
                        && binding.externalSource() == null
                        && binding.environmentId() != null);
    Map<String, String> systemSections =
        composeSections(
            new AgentPromptInput(
                agent.systemPrompt(),
                !identity.delegationPath().isEmpty(),
                toolBindings.stream().map(binding -> binding.descriptor().name()).toList(),
                boundShell
                    ? shares.effectiveCliPermissions(identity.actorId(), runtime.agentId(), true)
                    : List.of(),
                subagentBindings,
                collaboration,
                hostContext),
            requestPath,
            prepared != null);
    return new AgentTurnContext(subagentBindings, toolBindings, systemSections);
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
        new CurrentEnvironmentContext(placement.environmentId(), environment.getName(), null);
    if (prepared == null) {
      return selected;
    }
    CurrentEnvironmentContext previous = prepared.collaboration().environment();
    if (!selected.environmentId().equals(previous.environmentId())) {
      return selected;
    }
    return new CurrentEnvironmentContext(
        selected.environmentId(), selected.environmentName(), previous.operatingSystem());
  }

  private Map<String, String> composeSections(
      AgentPromptInput input, EntryPath requestPath, boolean freshHost) {
    Map<String, String> fresh = promptComposer.composeSections(input);
    if (freshHost) {
      return fresh;
    }
    Map<String, String> sections = new TreeMap<>(fresh);
    Map<String, String> existing =
        requestPath.systemContext().map(SystemContext::sections).orElse(null);
    if (existing != null) {
      putIfPresent(sections, existing, SystemSection.ENVIRONMENT);
      putIfPresent(sections, existing, SystemSection.SKILLS);
      putIfPresent(sections, existing, SystemSection.HOST_RULES);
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
      root = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, preparationJson);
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
      JsonNode context = builtin.get("collaboration");
      JsonNode environment = context.path("environment");
      if (environment.hasNonNull("environmentId")) {
        requiredId(environment, "environmentId");
      }
      CollaborationContext collaboration =
          HarnessJson.STRICT_DECIMAL.treeToValue(context, CollaborationContext.class);
      HostAgentContext host =
          HarnessJson.STRICT_DECIMAL.treeToValue(builtin.get("host"), HostAgentContext.class);
      return new BuiltinPreparation(collaboration, host);
    } catch (RuntimeException invalid) {
      throw rejection("turn preparation host context is invalid");
    }
  }

  private static void requiredId(JsonNode object, String field) {
    JsonNode value = object.get(field);
    DecimalLongs.parsePositive(
        value != null && value.isString() ? value.stringValue() : null, field);
  }

  private static List<SubagentBinding> subagents(
      AgentRuntime runtime, TurnIdentity.Placement placement) {
    List<SubagentBinding> result = new ArrayList<>();
    for (var subagent : runtime.subagents()) {
      if (AgentTools.eligibleSubagent(subagent, placement)) {
        result.add(
            new SubagentBinding(
                subagent.name(), subagent.description() == null ? "" : subagent.description()));
      }
    }
    return List.copyOf(result);
  }

  private List<ToolBinding> planTools(
      Long actor,
      List<String> tools,
      boolean hasSubagents,
      CurrentEnvironmentContext environment,
      TurnIdentity.Placement placement) {
    List<String> names = AgentTools.withDerived(tools, hasSubagents);
    var direct = directTools.select(actor, names);
    var seen = new HashSet<String>();
    List<ToolBinding> bindings = new ArrayList<>(names.size());
    EnvironmentId environmentId =
        environment.environmentId() == null ? null : EnvironmentId.of(environment.environmentId());
    String environmentName = environment.environmentName();
    for (String toolName : names) {
      if (toolName == null || toolName.isBlank()) {
        throw rejection("invalid agent tool name: " + toolName);
      }
      if (!seen.add(toolName)) {
        throw rejection("duplicate agent tool name: " + toolName);
      }
      ToolContribution contribution = harnessCatalog.findTool(toolName).orElse(null);
      if (contribution == null) {
        if (direct.conflicts().contains(toolName)) {
          throw rejection("ambiguous direct tool: " + toolName);
        }
        var entry = direct.tools().get(toolName);
        if (entry == null) {
          throw rejection("tool not found: " + toolName);
        }
        bindings.add(entry.binding());
        continue;
      }
      if (contribution.definition().visibility() != ToolVisibility.SELECTABLE
          && tools.contains(toolName)) {
        throw rejection("internal tool cannot be selected by an Agent: " + toolName);
      }
      EnvironmentSupport environmentSupport =
          contribution.tool().requirements().environmentSupport();
      EnvironmentId boundEnvironmentId =
          environmentSupport == EnvironmentSupport.NONE ? null : environmentId;
      String boundEnvironmentName =
          environmentSupport == EnvironmentSupport.NONE ? null : environmentName;
      bindings.add(
          new ToolBinding(
              contribution.definition(),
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
