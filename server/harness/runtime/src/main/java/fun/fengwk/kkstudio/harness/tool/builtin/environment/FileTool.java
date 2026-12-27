package fun.fengwk.kkstudio.harness.tool.builtin.environment;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.ToolArguments;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ReadWindowArguments;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityCatalog;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.spi.ResourceReadGateway;
import fun.fengwk.kkstudio.harness.tool.BoundEnvironment;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance.ExecutionFact;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolHistoryRenderer;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolRequirements;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 内置文件工具：{@code read}、{@code write}、{@code edit}、{@code grep}、{@code find}。
 *
 * <p>{@code read} 声明 {@link ToolRequirements#routed()}，{@code resource://} 路径由 Platform
 * 读取，其余路径交给绑定的 {@link BoundEnvironment}；{@code write}、{@code edit}、{@code grep}、{@code find} 声明
 * {@link ToolRequirements#environment()}，固定拥有环境调度亲和并在环境离线时等待。
 *
 * <p>无 Environment 时本地路径返回明确的 needs an Environment 错误。错误文案统一由 builtin 层补足纠正指引。
 */
public final class FileTool implements Tool {

  /** 五个文件工具各自的模型可见名、调用的 Environment capability 与副作用。 */
  public enum Operation {
    READ(BuiltinTools.READ, EnvironmentCapabilityIds.FS_READ, ToolSideEffect.READ_ONLY),
    WRITE(BuiltinTools.WRITE, EnvironmentCapabilityIds.FS_WRITE, ToolSideEffect.IDEMPOTENT),
    EDIT(BuiltinTools.EDIT, EnvironmentCapabilityIds.FS_EDIT, ToolSideEffect.NON_IDEMPOTENT),
    GREP(BuiltinTools.GREP, EnvironmentCapabilityIds.FS_GREP, ToolSideEffect.READ_ONLY),
    FIND(BuiltinTools.FIND, EnvironmentCapabilityIds.FS_FIND_FILES, ToolSideEffect.READ_ONLY);

    private final String toolName;
    private final EnvironmentCapabilityId capabilityId;
    private final ToolSideEffect sideEffect;

    Operation(String toolName, EnvironmentCapabilityId capabilityId, ToolSideEffect sideEffect) {
      this.toolName = toolName;
      this.capabilityId = capabilityId;
      this.sideEffect = sideEffect;
    }
  }

  private final Operation operation;
  private final ResourceReadGateway resourceReadGateway;
  private final EnvironmentCapabilityDescriptor capability;
  private final ToolDescriptor descriptor;

  public FileTool(Operation operation, ResourceReadGateway resourceReadGateway) {
    this.operation = Objects.requireNonNull(operation, "operation");
    this.resourceReadGateway = Objects.requireNonNull(resourceReadGateway, "resourceReadGateway");
    this.capability = EnvironmentCapabilityCatalog.require(operation.capabilityId);
    this.descriptor =
        new ToolDescriptor(
            operation.toolName,
            EnvironmentPrompts.load(operation.toolName + ".md"),
            operation.toolName,
            ToolArgumentCanonicalizer.modelSchema(operation.toolName, capability.inputSchema()),
            operation.sideEffect,
            capability.defaultTimeout());
  }

  @Override
  public ToolDescriptor descriptor() {
    return descriptor;
  }

  /** 本工具对应的 Environment capability 操作。 */
  public Operation operation() {
    return operation;
  }

  @Override
  public ToolRequirements requirements() {
    return operation == Operation.READ ? ToolRequirements.routed() : ToolRequirements.environment();
  }

  @Override
  public Duration resolveTimeout(ToolCall call) {
    return EnvironmentCapabilityTimeouts.resolve(capability, call);
  }

  @Override
  public Optional<ToolHistoryRenderer> historyRenderer() {
    return Optional.of(EnvironmentCapabilityRenderer.of(capability.id()));
  }

  @Override
  public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress)
      throws InterruptedException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    JsonNode arguments = ToolArguments.parse(request.call().argumentsJson());
    if (operation == Operation.READ) {
      try {
        ReadWindowArguments.parse(arguments);
      } catch (IllegalArgumentException failure) {
        return new ToolOutcome(ToolResult.error(request.call().id(), failure.getMessage()));
      }
    }
    String path = ToolArguments.text(arguments, "path");

    if (path != null && path.startsWith("resource://")) {
      if (operation != Operation.READ) {
        return new ToolOutcome(
            ToolResult.error(request.call().id(), "resource URIs are read-only"));
      }
      return new ToolOutcome(resourceReadGateway.read(request, progress));
    }

    Optional<BoundEnvironment> environment = request.context().environment();
    if (environment.isEmpty()) {
      return new ToolOutcome(noEnvironment(request));
    }
    return new ToolOutcome(withGuidance(environment.get().execute(capability, request, progress)));
  }

  /** 无环境时本地路径不派发，返回可理解的明确错误。 */
  private ToolResult noEnvironment(ToolExecutionRequest request) {
    return new ToolResult(
        request.call().id(),
        List.of(
            new TextResultContent(
                ToolErrorGuidance.message(
                    "This operation needs an Environment",
                    ExecutionFact.NOT_EXECUTED,
                    "Select an Environment for the branch and call "
                        + operation.toolName
                        + " again"))),
        true,
        "{}");
  }

  /** 只包装终止错误结果：保留原 toolCallId/details，替换为三段式纠正文案。 */
  private ToolResult withGuidance(ToolResult result) {
    if (!result.error()) {
      return result;
    }
    String whatFailed = firstText(result);
    if (ToolErrorGuidance.isGuided(whatFailed)) {
      // 已带执行事实（例如 daemon capability 已包装）：不重复包装。
      return result;
    }
    return new ToolResult(
        result.toolCallId(),
        List.of(
            new TextResultContent(
                ToolErrorGuidance.message(whatFailed, ExecutionFact.UNCERTAIN, nextAction()))),
        true,
        result.detailsJson());
  }

  private String nextAction() {
    return "Check the path under the selected Environment, then call "
        + operation.toolName
        + " again";
  }

  private String firstText(ToolResult result) {
    for (var content : result.contents()) {
      if (content instanceof TextResultContent text && !text.text().isBlank()) {
        return text.text();
      }
    }
    return operation.toolName + " failed";
  }
}
