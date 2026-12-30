package fun.fengwk.kkstudio.harness.tool.builtin.environment;

import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.harness.api.tool.ToolArgumentCanonicalizer;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityDescriptor;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.ShellTimeouts;
import fun.fengwk.kkstudio.harness.tool.ToolCall;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 环境能力超时解析工具。
 *
 * <p>提供 arguments 级显式超时解析：携带显式 {@code timeout_seconds} 时严格使用该值；process.exec 缺省按 {@code background}
 * 分别取后台或前台默认超时，其它 capability 缺省取 capability 默认超时。显式值必须是正整数，且不能超过对应上限。
 */
final class EnvironmentCapabilityTimeouts {

  /** Environment capability arguments 中的显式超时字段；它是该调用唯一被识别的显式超时来源。 */
  private static final String TIMEOUT_SECONDS_ARGUMENT = "timeout_seconds";

  // Execution deadlines and the Daemon timer use signed 64-bit nanoseconds.
  private static final long MAX_TIMEOUT_SECONDS = TimeUnit.NANOSECONDS.toSeconds(Long.MAX_VALUE);

  private EnvironmentCapabilityTimeouts() {}

  /**
   * 解析工具调用的有效超时。
   *
   * @param capability 环境能力描述符，非空
   * @param call 工具调用，非空
   * @return 解析后的有效超时时间，非空
   * @throws IllegalArgumentException 当 {@code timeout_seconds} 不是正整数或超过可用范围时抛出
   */
  static Duration resolve(EnvironmentCapabilityDescriptor capability, ToolCall call) {
    Objects.requireNonNull(capability, "capability");
    Objects.requireNonNull(call, "call");
    JsonNode arguments = JsonValues.readTree(call.argumentsJson());
    JsonNode explicit = arguments.get(TIMEOUT_SECONDS_ARGUMENT);
    boolean shell = capability.id().equals(EnvironmentCapabilityIds.PROCESS_EXEC);
    if (shell && explicit != null) {
      return Duration.ofSeconds(ToolArgumentCanonicalizer.shellTimeoutSeconds(explicit));
    }
    if (explicit == null || explicit.isNull()) {
      return shell && arguments.path("background").asBoolean(false)
          ? ShellTimeouts.BACKGROUND_DEFAULT
          : capability.defaultTimeout();
    }
    if (!explicit.isIntegralNumber()) {
      throw new IllegalArgumentException("timeout_seconds must be an integer");
    }
    if (!explicit.canConvertToLong() || explicit.longValue() > MAX_TIMEOUT_SECONDS) {
      throw new IllegalArgumentException("timeout_seconds must not exceed " + MAX_TIMEOUT_SECONDS);
    }
    long seconds = explicit.longValue();
    if (seconds <= 0) {
      throw new IllegalArgumentException("timeout_seconds must be positive: " + seconds);
    }
    return Duration.ofSeconds(seconds);
  }
}
