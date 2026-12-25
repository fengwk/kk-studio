package fun.fengwk.kkstudio.harness.runtime.execution;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.UUID;

/**
 * 测试构造执行身份、退出事实与日志记录的唯一入口。
 *
 * <p>生产代码只用 canonical 构造器；测试里常见的合成执行省略 TURN_START 关联、撤销时刻或能力，由本夹具补齐 null。
 */
public final class ExecutionExitFixtures {

  private ExecutionExitFixtures() {}

  public static ExecutionIdentity identity(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      String capability) {
    return new ExecutionIdentity(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        capability);
  }

  /** 不带 TURN_START 关联的本地 DRIVER/TOOL 身份。 */
  public static ExecutionIdentity localIdentity(
      UUID executionId,
      UUID threadId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind) {
    return identity(
        executionId,
        threadId,
        null,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        null,
        null,
        null);
  }

  /** 带 TURN_START 关联的本地 DRIVER/TOOL 身份。 */
  public static ExecutionIdentity localIdentity(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind) {
    return identity(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        null,
        null,
        null);
  }

  public static ExecutionExitFact fact(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      String capability,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt,
      Instant accessRevokedAt) {
    return new ExecutionExitFact(
        identity(
            executionId,
            threadId,
            turnStartEntryId,
            invocationId,
            attempt,
            ownerLeaseToken,
            kind,
            parentExecutionId,
            environmentId,
            capability),
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        accessRevokedAt);
  }

  public static ExecutionExitFact fact(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt,
      Instant accessRevokedAt) {
    return fact(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        null,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        accessRevokedAt);
  }

  public static ExecutionExitFact fact(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt) {
    return fact(
        executionId,
        threadId,
        turnStartEntryId,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        null,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        null);
  }

  public static ExecutionExitFact fact(
      UUID executionId,
      UUID threadId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitState state,
      Instant registeredAt,
      Instant confirmedAt,
      Instant abandonedAt) {
    return fact(
        executionId,
        threadId,
        null,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        null,
        state,
        registeredAt,
        confirmedAt,
        abandonedAt,
        null);
  }

  public static ExecutionExitJournalRecord journalRecord(
      UUID executionId,
      UUID threadId,
      UUID turnStartEntryId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      String capability,
      ExecutionExitJournalStage stage,
      ExecutionExitState targetState,
      Instant confirmedAt) {
    return new ExecutionExitJournalRecord(
        identity(
            executionId,
            threadId,
            turnStartEntryId,
            invocationId,
            attempt,
            ownerLeaseToken,
            kind,
            parentExecutionId,
            environmentId,
            capability),
        stage,
        targetState,
        confirmedAt);
  }

  public static ExecutionExitJournalRecord journalRecord(
      UUID executionId,
      UUID threadId,
      UUID invocationId,
      int attempt,
      UUID ownerLeaseToken,
      ExecutionExitKind kind,
      UUID parentExecutionId,
      EnvironmentId environmentId,
      ExecutionExitJournalStage stage,
      ExecutionExitState targetState,
      Instant confirmedAt) {
    return journalRecord(
        executionId,
        threadId,
        null,
        invocationId,
        attempt,
        ownerLeaseToken,
        kind,
        parentExecutionId,
        environmentId,
        null,
        stage,
        targetState,
        confirmedAt);
  }
}
