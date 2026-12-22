package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptInput;
import fun.fengwk.kkstudio.platform.harness.task.CollaborationContext;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Builtin 规划共用的 Agent Turn 目录解析：冻结 Agent metadata、placement-selected Environment、Subagent
 * bindings、tool bindings 与 system instruction。
 *
 * <p>The accepted turn identity supplies Agent metadata, placement and host facts. Only configured
 * tools require a runtime tool catalog lease.
 */
@Component
public final class DatabaseAgentTurnContextResolver {

  private final RuntimeToolCatalogSource toolCatalogSource;
  private final AgentPromptComposer promptComposer;

  public DatabaseAgentTurnContextResolver(
      RuntimeToolCatalogSource toolCatalogSource, AgentPromptComposer promptComposer) {
    this.toolCatalogSource = Objects.requireNonNull(toolCatalogSource, "toolCatalogSource");
    this.promptComposer = Objects.requireNonNull(promptComposer, "promptComposer");
  }

  /**
   * Resolves the turn context exclusively from the accepted frozen Agent snapshot and placement.
   */
  public AgentTurnContext resolve(
      UUID threadId,
      UUID rootSessionId,
      EntryPath path,
      TurnIdentity identity,
      JsonNode effectiveParameters) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(rootSessionId, "rootSessionId");
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(identity, "identity");
    Objects.requireNonNull(effectiveParameters, "effectiveParameters");

    JsonNode agentNode = effectiveParameters.path("agent");
    if (!agentNode.isObject()) {
      throw rejection("frozen Agent metadata is unavailable");
    }
    Agent agent = frozenAgent(identity, agentNode, effectiveParameters);
    AgentConfigDTO agentConfig = frozenAgentConfig(agentNode, effectiveParameters, identity);
    List<SubagentBinding> subagentBindings = frozenSubagents(effectiveParameters, identity);

    TurnIdentity.Placement placement = identity.placement();
    var frozen = TurnPreparation.builtinContext(effectiveParameters);
    if (placement != null
        && (frozen == null
            || !EnvironmentId.of(placement.environmentId())
                .equals(frozen.collaboration().environment().environmentId()))) {
      throw rejection("frozen host context is unavailable for the selected Environment");
    }
    CurrentEnvironmentContext environment =
        frozen == null ? CurrentEnvironmentContext.none() : frozen.collaboration().environment();
    CollaborationContext collaboration =
        frozen == null
            ? CollaborationContext.internal(rootSessionId, threadId)
            : forPlanThread(frozen.collaboration(), threadId);
    HostAgentContext hostContext = frozen == null ? HostAgentContext.EMPTY : frozen.hostContext();
    List<ToolBinding> toolBindings = planTools(agentConfig, environment, placement);
    Map<String, String> systemSections =
        promptComposer.composeSections(
            new AgentPromptInput(
                agent.systemPrompt(),
                toolBindings.stream().map(binding -> binding.descriptor().name()).toList(),
                subagentBindings,
                collaboration,
                hostContext));
    return new AgentTurnContext(
        agent,
        agentConfig,
        environment,
        subagentBindings,
        toolBindings,
        String.join("\n\n", systemSections.values()),
        systemSections);
  }

  private static CollaborationContext forPlanThread(CollaborationContext frozen, UUID threadId) {
    if (frozen.threadId().equals(threadId)) {
      return frozen;
    }
    return new CollaborationContext(
        frozen.spaceId(),
        frozen.spaceTitle(),
        frozen.sessionId(),
        threadId,
        frozen.environment(),
        frozen.architecture(),
        frozen.cwd(),
        frozen.mcpServers(),
        frozen.pluginNames());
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

  private Agent frozenAgent(TurnIdentity identity, JsonNode node, JsonNode effectiveParameters) {
    UUID agentId = uuidField(node, "id");
    UUID ownerId = uuidField(node, "ownerId");
    if (!agentId.equals(identity.agent().agentId())
        || !ownerId.equals(identity.agent().ownerId())
        || !textField(node, "driver").equals(identity.agent().driverId())) {
      throw rejection("frozen Agent identity does not match turn identity");
    }
    List<UUID> subagentIds =
        frozenSubagentNodes(effectiveParameters, identity).stream()
            .map(n -> uuidField(n, "id"))
            .toList();
    List<String> subagentNames =
        frozenSubagentNodes(effectiveParameters, identity).stream()
            .map(n -> textField(n, "name"))
            .toList();
    JsonNode launchArgsNode = node.path("launchArgs");
    List<String> launchArgs = textList(launchArgsNode, "launchArgs");
    JsonNode versionNode = node.path("version");
    if (!versionNode.isIntegralNumber()) {
      throw rejection("invalid frozen Agent field: version");
    }
    long version = versionNode.longValue();
    if (!Long.toString(version).equals(identity.agent().version())) {
      throw rejection("frozen Agent version does not match turn identity");
    }
    try {
      return Agent.builder()
          .id(agentId)
          .ownerUserId(ownerId)
          .name(textField(node, "name"))
          .description(nullableText(node, "description"))
          .driver(textField(node, "driver"))
          .environmentId(nullableUuid(node, "environmentId"))
          .defaultModelId(nullableUuid(node, "defaultModelId"))
          .systemPrompt(nullableText(node, "systemPrompt"))
          .variant(nullableText(node, "variant"))
          .tools(textList(node.path("tools"), "tools"))
          .skills(textList(node.path("skills"), "skills"))
          .subagentIds(subagentIds)
          .subagentNames(subagentNames)
          .runtime(nullableText(node, "runtime"))
          .model(nullableText(node, "model"))
          .effort(nullableText(node, "effort"))
          .nativeAgent(nullableText(node, "nativeAgent"))
          .launchArgs(launchArgs)
          .execution(identity.agent().settings().execution())
          .version(version)
          .build();
    } catch (IllegalArgumentException | NullPointerException error) {
      throw rejection("invalid frozen Agent metadata: " + messageOrClass(error));
    }
  }

  private static AgentConfigDTO frozenAgentConfig(
      JsonNode agentNode, JsonNode parameters, TurnIdentity identity) {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setEnvironmentId(nullableUuid(agentNode, "environmentId"));
    config.setTools(textList(agentNode.path("tools"), "tools"));
    config.setSkills(textList(agentNode.path("skills"), "skills"));
    config.setSubagents(
        frozenSubagentNodes(parameters, identity).stream()
            .map(node -> textField(node, "name"))
            .toList());
    return config;
  }

  private static List<SubagentBinding> frozenSubagents(JsonNode parameters, TurnIdentity identity) {
    return frozenSubagentNodes(parameters, identity).stream()
        .map(
            node ->
                new SubagentBinding(
                    textField(node, "name"),
                    nullableText(node, "description") == null
                        ? ""
                        : nullableText(node, "description")))
        .toList();
  }

  private static List<JsonNode> frozenSubagentNodes(JsonNode parameters, TurnIdentity identity) {
    JsonNode subagents = parameters.path("subagents");
    if (!subagents.isArray()) {
      throw rejection("frozen subagent metadata is unavailable");
    }
    List<JsonNode> result = new ArrayList<>(subagents.size());
    subagents.forEach(
        node -> {
          UUID environment = nullableUuid(node, "environmentId");
          if (environment == null
              || (identity.placement() != null
                  && environment.equals(identity.placement().environmentId()))) {
            result.add(node);
          }
        });
    return List.copyOf(result);
  }

  private static List<String> textList(JsonNode node, String field) {
    if (!node.isArray()) {
      throw rejection("invalid frozen Agent field: " + field);
    }
    List<String> values = new ArrayList<>(node.size());
    node.forEach(
        value -> {
          if (!value.isTextual()) {
            throw rejection("invalid frozen Agent field: " + field);
          }
          values.add(value.textValue());
        });
    return List.copyOf(values);
  }

  private static String textField(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (!value.isTextual() || value.textValue().isBlank()) {
      throw rejection("invalid frozen Agent field: " + field);
    }
    return value.textValue();
  }

  private static String nullableText(JsonNode node, String field) {
    JsonNode value = node.path(field);
    if (value.isMissingNode() || value.isNull()) {
      return null;
    }
    if (!value.isTextual()) {
      throw rejection("invalid frozen Agent field: " + field);
    }
    return value.textValue();
  }

  private static UUID uuidField(JsonNode node, String field) {
    String value = textField(node, field);
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      throw rejection("invalid frozen Agent field: " + field);
    }
  }

  private static UUID nullableUuid(JsonNode node, String field) {
    String value = nullableText(node, field);
    if (value == null) {
      return null;
    }
    try {
      return UUID.fromString(value);
    } catch (IllegalArgumentException error) {
      throw rejection("invalid frozen Agent field: " + field);
    }
  }

  /**
   * 从冻结 Agent 配置派生本 turn 的模型可见工具名；运行所需工具由 Agent 配置显式声明。
   *
   * <p>Agent 只能声明 SELECTABLE 工具；Catalog 缺该工具时按通用规则拒绝规划，绝不静默少一个受控工具。
   */
  private List<String> resolveToolNames(RuntimeToolCatalog catalog, AgentConfigDTO config) {
    LinkedHashSet<String> toolNames = new LinkedHashSet<>();
    for (String toolName : config.getTools()) {
      if ("task".equals(toolName) && config.getSubagents().isEmpty()) {
        continue;
      }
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
      if (!toolNames.add(toolName)) {
        throw rejection("duplicate agent tool name: " + toolName);
      }
    }
    if (toolNames.contains("task") || toolNames.contains("shell")) {
      toolNames.add("job_list");
      toolNames.add("job_cancel");
    }
    return List.copyOf(toolNames);
  }

  /**
   * 按 Agent 配置派生的精确顺序逐一冻结工具绑定。所有工具始终声明给模型；环境需求工具在 branch 未选择环境时冻结为 null 路由， 调用时由工具返回确定性的
   * needs-an-Environment 结果。branch 已选择环境时冻结内部路由身份与环境名。OPTIONAL 工具在已选环境时冻结环境，未选环境时两者为 null；NONE
   * 工具始终不绑定环境。贡献声明的固定 {@code requiredEnvironmentId} 只在 branch 已选择另一个非 null 环境时确定性拒绝。
   * 缺失能力仍立即拒绝，绝不静默跳过。
   */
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

  private static String messageOrClass(RuntimeException error) {
    String detail = error.getMessage();
    return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
  }
}
