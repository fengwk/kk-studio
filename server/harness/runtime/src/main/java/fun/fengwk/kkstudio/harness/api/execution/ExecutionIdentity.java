package fun.fengwk.kkstudio.harness.api.execution;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityId;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次具体执行代次的不可变身份：日志、数据库登记与退出证明共用同一份身份，登记后不可更换。
 *
 * <p>远端执行（{@link ExecutionExitKind#REMOTE}）必须挂在父执行下并绑定执行环境；其余执行没有父执行，其中 {@link
 * ExecutionExitKind#LOCAL_EXECUTION} 与 {@link ExecutionExitKind#JOB} 绑定执行环境，Studio 本地的 {@link
 * ExecutionExitKind#DRIVER} 与 {@link ExecutionExitKind#TOOL} 没有环境。能力只属于 REMOTE 与 JOB。
 *
 * <p>逻辑 Invocation 被删除、Work 被 Stop 清掉，都不改变这一身份；旧代确认也不能确认新代。
 */
public record ExecutionIdentity(
    Long executionId,
    Long threadId,
    Long turnStartEntryId,
    Long invocationId,
    int attempt,
    UUID ownerLeaseToken,
    ExecutionExitKind kind,
    Long parentExecutionId,
    EnvironmentId environmentId,
    String capability) {

  public ExecutionIdentity {
    if (executionId != null && executionId <= 0) {
      throw new IllegalArgumentException("executionId must be positive");
    }
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (turnStartEntryId != null && turnStartEntryId <= 0) {
      throw new IllegalArgumentException("turnStartEntryId must be positive");
    }
    if (invocationId != null && invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    if (parentExecutionId != null && parentExecutionId <= 0) {
      throw new IllegalArgumentException("parentExecutionId must be positive");
    }
    executionId = Objects.requireNonNull(executionId, "executionId");
    threadId = Objects.requireNonNull(threadId, "threadId");
    invocationId = Objects.requireNonNull(invocationId, "invocationId");
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt must be positive");
    }
    ownerLeaseToken = Objects.requireNonNull(ownerLeaseToken, "ownerLeaseToken");
    kind = Objects.requireNonNull(kind, "kind");
    if (kind == ExecutionExitKind.REMOTE) {
      parentExecutionId = Objects.requireNonNull(parentExecutionId, "parentExecutionId");
      if (parentExecutionId.equals(executionId)) {
        throw new IllegalArgumentException("remote execution cannot parent itself");
      }
      environmentId = Objects.requireNonNull(environmentId, "environmentId");
    } else {
      if (parentExecutionId != null) {
        throw new IllegalArgumentException("only a remote execution has a parent execution");
      }
      if (kind == ExecutionExitKind.LOCAL_EXECUTION || kind == ExecutionExitKind.JOB) {
        environmentId = Objects.requireNonNull(environmentId, "environmentId");
      } else if (environmentId != null) {
        throw new IllegalArgumentException("a Studio execution cannot have an environment id");
      }
    }
    if (capability != null) {
      if (kind != ExecutionExitKind.REMOTE && kind != ExecutionExitKind.JOB) {
        throw new IllegalArgumentException(
            "only a remote or job execution can have an invocation capability");
      }
      new EnvironmentCapabilityId(capability);
    }
  }
}
