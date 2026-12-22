package fun.fengwk.kkstudio.harness.contributor.api;

import fun.fengwk.kkstudio.common.schema.InputValidator;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;

import java.time.Duration;
import java.util.Objects;

/**
 * 提交给 Tool SPI 的单次执行请求。
 *
 * <p>构造时严格校验已归一化的执行副本。数字与 null 容错、路径解析由 ToolArgumentCanonicalizer 在声明与 invocation 请求边界统一完成，此处不重复转换。
 *
 * <p>{@code timeout} 是执行前解析完成的唯一有效执行超时（由 {@link Tool#resolveTimeout(ToolCall)} 给出）： {@link
 * Duration#ZERO} 表示没有执行 deadline。执行层不得再做默认值回落、上限截断或取最小值。
 *
 * <p>冻结目录属于 ToolBinding；此请求只携带归一化后的工具参数。
 */
public record ToolExecutionRequest(
    ToolDescriptor descriptor, ToolCall call, Duration timeout, ToolExecutionContext context) {

  /** 无 invocation context 的直调请求。 */
  public ToolExecutionRequest(ToolDescriptor descriptor, ToolCall call, Duration timeout) {
    this(descriptor, call, timeout, null);
  }

  public ToolExecutionRequest {
    descriptor = Objects.requireNonNull(descriptor, "descriptor");
    call = Objects.requireNonNull(call, "call");
    InputValidator.validate(call.argumentsJson(), descriptor.inputSchema());
    timeout = Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must not be negative");
    }
  }
}
