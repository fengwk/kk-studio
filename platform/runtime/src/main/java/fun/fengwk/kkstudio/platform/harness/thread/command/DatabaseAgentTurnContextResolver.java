package fun.fengwk.kkstudio.platform.harness.thread.command;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.tool.ContributorBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.builtin.subagent.TaskTool;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.configuration.AgentConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.RuntimeToolCatalogSource;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonReadyMetadata;
import fun.fengwk.kkstudio.platform.environment.Environment;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentConnection;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptComposer;
import fun.fengwk.kkstudio.platform.harness.task.AgentPromptInput;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;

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
 * <p>Agent metadata and placement are supplied by the accepted turn identity. This class reads the
 * Environment row and READY host facts, then rents one runtime tool catalog. Model, Provider,
 * cache, and budget resolution remain outside this class.
 */
@Component
public final class DatabaseAgentTurnContextResolver {

  private final RuntimeToolCatalogSource toolCatalogSource;
  private final EnvironmentRegistry environmentRegistry;
  private final EnvironmentRepository environmentRepository;
  private final AgentPromptComposer promptComposer;
  private final SchemaJsonCodec schemaCodec;

  @Autowired
  public DatabaseAgentTurnContextResolver(
      RuntimeToolCatalogSource toolCatalogSource,
      EnvironmentRegistry environmentRegistry,
      EnvironmentRepository environmentRepository,
      AgentPromptComposer promptComposer) {
    this.toolCatalogSource = Objects.requireNonNull(toolCatalogSource, "toolCatalogSource");
    this.environmentRegistry = Objects.requireNonNull(environmentRegistry, "environmentRegistry");
    this.environmentRepository =
        Objects.requireNonNull(environmentRepository, "environmentRepository");
    this.promptComposer = Objects.requireNonNull(promptComposer, "promptComposer");
    this.schemaCodec = new SchemaJsonCodec();
  }

  /** Retained for source compatibility with callers being migrated to frozen turn identity. */
  public DatabaseAgentTurnContextResolver(
      AgentRepository agentRepository,
      AgentConfigCodec agentConfigCodec,
      RuntimeToolCatalogSource toolCatalogSource,
      EnvironmentRegistry environmentRegistry,
      EnvironmentRepository environmentRepository,
      AgentPromptComposer promptComposer) {
    this(toolCatalogSource, environmentRegistry, environmentRepository, promptComposer);
    Objects.requireNonNull(agentRepository, "agentRepository");
    Objects.requireNonNull(agentConfigCodec, "agentConfigCodec");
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
    AgentConfigDTO agentConfig = frozenAgentConfig(agentNode, effectiveParameters);
    List<SubagentBinding> subagentBindings = frozenSubagents(effectiveParameters);

    Environment selectedEnvironment = null;
    TurnIdentity.Placement placement = identity.placement();
    if (placement != null) {
      selectedEnvironment = environmentRepository.getById(placement.environmentId());
      if (selectedEnvironment == null || selectedEnvironment.getArchivedAt() != null) {
        throw rejection("environment not found: " + placement.environmentId());
      }
    }
    CurrentEnvironmentContext currentEnvironment = currentEnvironment(selectedEnvironment);
    EnvironmentId environmentId = currentEnvironment.environmentId();

    try (RuntimeToolCatalogSource.Lease lease = toolCatalogSource.acquire()) {
      List<String> toolNames = resolveToolNames(lease.catalog(), agentConfig);
      PlannedTools tools =
          resolveTools(lease.catalog(), environmentId, selectedEnvironment, toolNames);
      Map<String, String> systemSections =
          systemSections(
              agent.systemPrompt(),
              currentEnvironment,
              tools.bindings().stream().map(binding -> binding.descriptor().name()).toList(),
              subagentBindings);
      String systemInstruction = String.join("\n\n", systemSections.values());
      return new AgentTurnContext(
          agent,
          agentConfig,
          currentEnvironment,
          subagentBindings,
          tools.bindings(),
          tools.candidates(),
          systemInstruction,
          systemSections);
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
        frozenSubagentNodes(effectiveParameters).stream().map(n -> uuidField(n, "id")).toList();
    List<String> subagentNames =
        frozenSubagentNodes(effectiveParameters).stream().map(n -> textField(n, "name")).toList();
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

  private static AgentConfigDTO frozenAgentConfig(JsonNode agentNode, JsonNode parameters) {
    AgentConfigDTO config = new AgentConfigDTO();
    config.setTools(textList(agentNode.path("tools"), "tools"));
    config.setSkills(textList(agentNode.path("skills"), "skills"));
    config.setSubagents(
        frozenSubagentNodes(parameters).stream().map(node -> textField(node, "name")).toList());
    return config;
  }

  private static List<SubagentBinding> frozenSubagents(JsonNode parameters) {
    return frozenSubagentNodes(parameters).stream()
        .map(
            node ->
                new SubagentBinding(
                    textField(node, "name"),
                    nullableText(node, "description") == null
                        ? ""
                        : nullableText(node, "description")))
        .toList();
  }

  private static List<JsonNode> frozenSubagentNodes(JsonNode parameters) {
    JsonNode subagents = parameters.path("subagents");
    if (!subagents.isArray()) {
      throw rejection("frozen subagent metadata is unavailable");
    }
    List<JsonNode> result = new ArrayList<>(subagents.size());
    subagents.forEach(result::add);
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
    if (!config.getSubagents().isEmpty()) {
      // task 只由非空 subagents allowlist 声明：递归深度是调用期 gate，绝不动态裁剪工具面。
      toolNames.add(TaskTool.NAME);
    }
    return List.copyOf(toolNames);
  }

  /**
   * 按最新 Agent 配置派生的精确顺序逐一规划候选工具。所有工具始终声明给模型；环境需求工具在 branch 未选择环境时冻结为 null 路由， 调用时由工具返回确定性的
   * needs-an-Environment 结果。branch 已选择环境时冻结内部路由身份与环境名。OPTIONAL 工具在已选环境时冻结环境，未选环境时两者为 null；NONE
   * 工具始终不绑定环境。贡献声明的固定 {@code requiredEnvironmentId} 只在 branch 已选择另一个非 null 环境时确定性拒绝。
   * 缺失能力仍立即拒绝，绝不静默跳过。
   *
   * <p>候选按 Agent 配置顺序返回，与冻结的模型工具面顺序一致。
   */
  private PlannedTools resolveTools(
      RuntimeToolCatalog catalog,
      EnvironmentId environmentId,
      Environment selectedEnvironment,
      List<String> toolNames) {
    List<ToolBinding> bindings = new ArrayList<>(toolNames.size());
    List<LiveTurnPlan.CandidateTool> candidates = new ArrayList<>(toolNames.size());
    String environmentName = selectedEnvironment == null ? null : selectedEnvironment.getName();
    for (String toolName : toolNames) {
      ToolContribution contribution = catalog.findTool(toolName).orElse(null);
      if (contribution == null) {
        throw rejection("tool not found: " + toolName);
      }
      EnvironmentSupport environmentSupport = contribution.requirements().environmentSupport();
      String inputSchemaJson =
          schemaCodec.encode(contribution.definition().descriptor().inputSchema());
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
              boundEnvironmentName));
      candidates.add(candidateTool(contribution, inputSchemaJson));
    }
    return new PlannedTools(List.copyOf(bindings), List.copyOf(candidates));
  }

  private static LiveTurnPlan.CandidateTool candidateTool(
      ToolContribution contribution, String inputSchemaJson) {
    return new LiveTurnPlan.CandidateTool(
        contribution.definition().descriptor().name(),
        contribution.definition().descriptor().description(),
        inputSchemaJson,
        contribution.requirements().environmentSupport(),
        contribution.id().toString());
  }

  /**
   * 当前 Environment 的宿主事实只来自最近一次被接受的 READY payload：连接行从未 READY 时所有可选事实保持 null，绝不伪造或回退到 Platform
   * 主机。未选择 Environment 时上下文不携带任何宿主事实。
   */
  private CurrentEnvironmentContext currentEnvironment(Environment selected) {
    if (selected == null) {
      return CurrentEnvironmentContext.none();
    }
    EnvironmentId environmentId = EnvironmentId.of(selected.getId());
    EnvironmentConnection connection = environmentRegistry.find(environmentId).orElse(null);
    return CurrentEnvironmentContext.selected(
        environmentId, selected.getName(), selected.getNote(), hostFacts(connection));
  }

  private static DaemonHostInfo hostFacts(EnvironmentConnection connection) {
    DaemonReadyMetadata ready = connection == null ? null : connection.readyMetadata();
    return ready == null ? null : ready.hostInfo();
  }

  /** 本轮请求唯一的系统指令由 Agent 正文、Environment、工具与 Subagents 组合，不写入会话消息。 */
  private Map<String, String> systemSections(
      String systemPrompt,
      CurrentEnvironmentContext currentEnvironment,
      List<String> toolNames,
      List<SubagentBinding> subagentBindings) {
    Map<String, String> sections =
        promptComposer.composeSections(
            new AgentPromptInput(systemPrompt, currentEnvironment, toolNames, subagentBindings));
    if (sections.isEmpty()) {
      throw rejection("system instruction must not be blank");
    }
    return sections;
  }

  private static AgentTurnContextException rejection(String message) {
    return new AgentTurnContextException(message);
  }

  private static String messageOrClass(RuntimeException error) {
    String detail = error.getMessage();
    return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
  }

  /** 一次工具规划的全部事实：冻结进 spec 的 bindings 与 Agent 配置顺序的候选投影。 */
  private record PlannedTools(
      List<ToolBinding> bindings, List<LiveTurnPlan.CandidateTool> candidates) {}
}
