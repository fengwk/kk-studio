package fun.fengwk.kkstudio.harness.api.tool;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.LexicalTargetPath;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;

import java.util.Objects;

/**
 * 单次 Tool invocation 的冻结 binding：完整 Agent tool definition、环境支持级别、可选 Environment 路由身份 / 名称。
 *
 * <p>{@link AgentToolDefinition#descriptor()} 的 name 同时是 model contract、durable registry 与
 * permission identity。
 *
 * <p>执行时按工具名在当前目录中取回工具，并要求完整定义一致；工具已移除或定义已变化时调用以确定性错误失败，绝不按新定义执行旧参数。
 *
 * <p>{@link EnvironmentSupport#NONE} 不携带环境；{@link EnvironmentSupport#ROUTED} 与 {@link
 * EnvironmentSupport#REQUIRED} 均可携带当前选择，也可以完全不携带。缺环境的 REQUIRED 工具仍可声明给模型，其调用会由工具返回
 * needs-an-Environment 未执行结果。
 *
 * <p>{@code environmentId} 与 {@code environmentName} 同源，必须同时存在或同时缺失。{@code environmentName}
 * 是当前分支冻结的用户可见 Environment 名，由工具历史动作渲染器用于描述该次操作。
 *
 * <p>{@code externalSource} 是宿主目录的冻结来源标识，不发给模型。固定目录的工具没有此标识。
 */
public record ToolBinding(
    AgentToolDefinition definition,
    EnvironmentSupport environmentSupport,
    EnvironmentId environmentId,
    String environmentName,
    String workdir,
    @Nullable String externalSource) {

  public ToolBinding(
      AgentToolDefinition definition,
      EnvironmentSupport environmentSupport,
      EnvironmentId environmentId,
      String environmentName,
      String workdir) {
    this(definition, environmentSupport, environmentId, environmentName, workdir, null);
  }

  public ToolBinding {
    definition = Objects.requireNonNull(definition, "definition");
    environmentSupport = Objects.requireNonNull(environmentSupport, "environmentSupport");
    if (environmentSupport == EnvironmentSupport.NONE) {
      requireWithoutEnvironment(environmentId, environmentName);
    } else if ((environmentId == null) != (environmentName == null)) {
      throw new IllegalArgumentException(
          "environmentId and environmentName must be present together or absent together");
    }
    if ((environmentId == null) != (workdir == null)) {
      throw new IllegalArgumentException(
          "environmentId and workdir must be present together or absent together");
    }
    if (workdir != null && (!LexicalTargetPath.isAbsolute(workdir) || workdir.indexOf('\0') >= 0)) {
      throw new IllegalArgumentException("workdir must be an absolute path without NUL");
    }
    if (environmentName != null && environmentName.isBlank()) {
      throw new IllegalArgumentException("environmentName must be null or non-blank");
    }
    if (externalSource != null && externalSource.isBlank()) {
      throw new IllegalArgumentException("externalSource must not be blank");
    }
  }

  /** 便捷取得 model contract，避免调用方重复穿透 definition。 */
  public ToolDescriptor descriptor() {
    return definition.descriptor();
  }

  private static void requireWithoutEnvironment(EnvironmentId environmentId, String name) {
    if (environmentId != null || name != null) {
      throw new IllegalArgumentException("EnvironmentSupport.NONE must not carry an environment");
    }
  }
}
