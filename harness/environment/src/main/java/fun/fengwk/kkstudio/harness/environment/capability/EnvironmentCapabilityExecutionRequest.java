package fun.fengwk.kkstudio.harness.environment.capability;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * 发给本地或远端 Environment Capability 的单次执行请求。
 *
 * <p>{@code timeout} 是已经解析完成的唯一有效执行超时：{@link Duration#ZERO} 表示本次调用没有执行 deadline。执行层不得再做
 * fallback、min clamp 或二次默认值解析。
 *
 * <p>工具的 {@code workdir} 仍只来自具体工具 arguments；单独携带的 execution cwd 是该执行的冻结授权目录，不改变工具请求的 workdir。
 */
public record EnvironmentCapabilityExecutionRequest(
    EnvironmentCapabilityDescriptor descriptor,
    EnvironmentCapabilityCall call,
    Duration timeout,
    ExpectedFile expectedFile,
    Execution execution,
    String imageInputTier) {

  /** 普通能力调用不携带文件前置条件。 */
  public EnvironmentCapabilityExecutionRequest(
      EnvironmentCapabilityDescriptor descriptor,
      EnvironmentCapabilityCall call,
      Duration timeout) {
    this(descriptor, call, timeout, null, null, null);
  }

  /** Ordinary capability call with a file precondition. */
  public EnvironmentCapabilityExecutionRequest(
      EnvironmentCapabilityDescriptor descriptor,
      EnvironmentCapabilityCall call,
      Duration timeout,
      ExpectedFile expectedFile) {
    this(descriptor, call, timeout, expectedFile, null, null);
  }

  /** Capability call with both a file precondition and execution identity. */
  public EnvironmentCapabilityExecutionRequest(
      EnvironmentCapabilityDescriptor descriptor,
      EnvironmentCapabilityCall call,
      Duration timeout,
      ExpectedFile expectedFile,
      Execution execution) {
    this(descriptor, call, timeout, expectedFile, execution, null);
  }

  /** Scoped process.exec call without a file precondition. */
  public EnvironmentCapabilityExecutionRequest(
      EnvironmentCapabilityDescriptor descriptor,
      EnvironmentCapabilityCall call,
      Duration timeout,
      Execution execution) {
    this(descriptor, call, timeout, null, execution, null);
  }

  public EnvironmentCapabilityExecutionRequest {
    descriptor = Objects.requireNonNull(descriptor, "descriptor");
    call = Objects.requireNonNull(call, "call").validateFor(descriptor);
    timeout = Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must not be negative");
    }
    if (execution != null && !EnvironmentCapabilityIds.PROCESS_EXEC.equals(descriptor.id())) {
      throw new IllegalArgumentException("execution is only valid for process.exec");
    }
    if (imageInputTier != null
        && !imageInputTier.equals("720P")
        && !imageInputTier.equals("1080P")
        && !imageInputTier.equals("ORIGINAL")) {
      throw new IllegalArgumentException("imageInputTier must be 720P, 1080P, or ORIGINAL");
    }
    if (expectedFile != null) {
      boolean edit = EnvironmentCapabilityIds.FS_EDIT.equals(descriptor.id());
      boolean write = EnvironmentCapabilityIds.FS_WRITE.equals(descriptor.id());
      if (!edit && !write) {
        throw new IllegalArgumentException("expectedFile is only valid for fs.edit or fs.write");
      }
      if (edit && expectedFile.sha256() == null) {
        throw new IllegalArgumentException("expectedFile.sha256 is required for fs.edit");
      }
    }
  }

  /** Frozen execution identity vouched for by Studio on the authenticated control stream. */
  public record Execution(UUID executionId, UUID turnId, String cwd) {

    public Execution {
      Objects.requireNonNull(executionId, "executionId");
      Objects.requireNonNull(turnId, "turnId");
      Objects.requireNonNull(cwd, "cwd");
    }
  }
}
