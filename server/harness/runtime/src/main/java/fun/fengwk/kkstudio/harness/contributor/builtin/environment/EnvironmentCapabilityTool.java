package fun.fengwk.kkstudio.harness.contributor.builtin.environment;

import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.contributor.api.BoundEnvironment;
import fun.fengwk.kkstudio.harness.contributor.api.Tool;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionContext;
import fun.fengwk.kkstudio.harness.contributor.api.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderer;
import fun.fengwk.kkstudio.harness.contributor.api.ToolOutcome;
import fun.fengwk.kkstudio.harness.contributor.api.ToolRequirements;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance;
import fun.fengwk.kkstudio.harness.tool.ToolErrorGuidance.ExecutionFact;
import fun.fengwk.kkstudio.harness.tool.ToolResult;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/** 委托至 BoundEnvironment 执行的具体环境能力 Tool 实现。 */
public final class EnvironmentCapabilityTool implements Tool {

  private final ToolDescriptor descriptor;
  private final EnvironmentCapabilityDescriptor capability;

  public EnvironmentCapabilityTool(
      ToolDescriptor descriptor, EnvironmentCapabilityDescriptor capability) {
    this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    this.capability = Objects.requireNonNull(capability, "capability");
    if (!Objects.equals(descriptor.inputSchema(), capability.inputSchema())
        && !isShellModelSchema(descriptor, capability)) {
      throw new IllegalArgumentException(
          "descriptor inputSchema does not match capability inputSchema");
    }
    if (!Objects.equals(descriptor.defaultTimeout(), capability.defaultTimeout())) {
      throw new IllegalArgumentException(
          "descriptor defaultTimeout does not match capability defaultTimeout");
    }
  }

  private static boolean isShellModelSchema(
      ToolDescriptor descriptor, EnvironmentCapabilityDescriptor capability) {
    var modelSchema = descriptor.inputSchema();
    var capabilitySchema = capability.inputSchema();
    if (!"shell".equals(descriptor.name())
        || !EnvironmentCapabilityIds.PROCESS_EXEC.equals(capability.id())
        || !capabilitySchema.required().contains("workdir")
        || modelSchema.required().contains("workdir")
        || !modelSchema.properties().keySet().equals(capabilitySchema.properties().keySet())
        || !modelSchema.properties().entrySet().stream()
            .filter(entry -> !entry.getKey().equals("workdir"))
            .allMatch(
                entry ->
                    Objects.equals(
                        capabilitySchema.properties().get(entry.getKey()), entry.getValue()))
        || !(modelSchema.properties().get("workdir") instanceof StringSchema)
        || !(capabilitySchema.properties().get("workdir") instanceof StringSchema)
        || modelSchema.additionalProperties() != capabilitySchema.additionalProperties()) {
      return false;
    }
    var required = new LinkedHashSet<>(capabilitySchema.required());
    required.remove("workdir");
    return required.equals(modelSchema.required());
  }

  @Override
  public ToolDescriptor descriptor() {
    return descriptor;
  }

  public EnvironmentCapabilityDescriptor capability() {
    return capability;
  }

  @Override
  public ToolRequirements requirements() {
    return ToolRequirements.environment();
  }

  /**
   * 只有本工具声明了 arguments 级超时契约：归一化 arguments 携带显式 {@code timeout_seconds} 时严格使用该值，缺省时使用 capability
   * 的默认超时。显式值可以比默认值更短或更长，两者不取最小值，也不存在产品上限。
   *
   * <p>{@code timeout_seconds} 的 schema 只声明 {@code integer}；正数约束由 {@link
   * EnvironmentCapabilityTimeouts#resolve} 在执行前强制。非正数既不是合法覆盖，也不表示「无 deadline」，而是 fail closed
   * 的非法请求，由 Gateway 收敛为确定性的 {@code INVALID_REQUEST} 失败。
   */
  @Override
  public Duration resolveTimeout(ToolCall call) {
    return EnvironmentCapabilityTimeouts.resolve(capability, call);
  }

  /**
   * Environment 能力的历史动作保留目标、{@code workdir}、Environment 名与改变解释的匹配标志，省略 timeout、limit、分页与列偏移等执行预算或
   * 结果窗口参数。
   */
  @Override
  public Optional<ToolHistoryRenderer> historyRenderer() {
    return Optional.of(EnvironmentCapabilityRenderer.of(capability.id()));
  }

  @Override
  public ToolOutcome execute(ToolExecutionRequest request, Consumer<ToolResult> progress)
      throws InterruptedException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(progress, "progress");
    ToolExecutionContext context = request.context();
    Optional<BoundEnvironment> environment =
        context == null ? Optional.empty() : context.environment();
    if (environment.isEmpty()) {
      return new ToolOutcome(
          new ToolResult(
              request.call().id(),
              List.of(
                  new TextResultContent(
                      ToolErrorGuidance.message(
                          "This operation needs an Environment",
                          ExecutionFact.NOT_EXECUTED,
                          "Select an Environment for the branch and call "
                              + descriptor.name()
                              + " again"))),
              true,
              "{}"));
    }
    return new ToolOutcome(environment.get().execute(capability, request, progress));
  }
}
