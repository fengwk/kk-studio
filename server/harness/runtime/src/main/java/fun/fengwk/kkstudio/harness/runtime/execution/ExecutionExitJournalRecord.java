package fun.fengwk.kkstudio.harness.runtime.execution;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 执行日志记录：冻结完整执行身份，并只携带当前阶段的证据。
 *
 * <p>PREPARED 只保存身份；EXIT_PROOF 额外保存目标真实证据与确认时刻。记录不包含模型输出、用户输入或任何业务内容。
 */
public record ExecutionExitJournalRecord(
    ExecutionIdentity identity,
    ExecutionExitJournalStage stage,
    ExecutionExitState targetState,
    Instant confirmedAt) {

  public ExecutionExitJournalRecord {
    identity = Objects.requireNonNull(identity, "identity");
    stage = Objects.requireNonNull(stage, "stage");
    requireStageEvidence(stage, identity.kind(), targetState, confirmedAt);
  }

  /** PREPARED 只冻结身份；EXIT_PROOF 必须携带与 kind 相容的真实退出证据与确认时间。 */
  private static void requireStageEvidence(
      ExecutionExitJournalStage stage,
      ExecutionExitKind kind,
      ExecutionExitState targetState,
      Instant confirmedAt) {
    if (stage == ExecutionExitJournalStage.PREPARED) {
      if (kind.external()) {
        throw new IllegalArgumentException("an external execution has no local prepared lifecycle");
      }
      if (targetState != null) {
        throw new IllegalArgumentException("a prepared execution has no exit evidence");
      }
      if (confirmedAt != null) {
        throw new IllegalArgumentException("a prepared execution has no confirmation time");
      }
      return;
    }
    Objects.requireNonNull(targetState, "targetState");
    if (!targetState.confirmed()) {
      throw new IllegalArgumentException("journal target must be real exit evidence");
    }
    targetState.requireApplicableTo(kind);
    Objects.requireNonNull(confirmedAt, "confirmedAt");
    MillisecondTime.requireMillisecondPrecision(confirmedAt);
  }

  /** 允许本地 body 之前的持久声明：只冻结执行身份。 */
  public static ExecutionExitJournalRecord prepared(ExecutionIdentity identity) {
    Objects.requireNonNull(identity, "identity");
    return new ExecutionExitJournalRecord(identity, ExecutionExitJournalStage.PREPARED, null, null);
  }

  /** 用精确事实与真实证据构造 EXIT_PROOF；未登记或身份不符的事实不能生成证明。 */
  public static ExecutionExitJournalRecord exitProof(
      ExecutionExitFact fact, ExecutionExitState state, Instant confirmedAt) {
    Objects.requireNonNull(fact, "fact");
    return new ExecutionExitJournalRecord(
        fact.identity(), ExecutionExitJournalStage.EXIT_PROOF, state, confirmedAt);
  }

  /** 用记录中的身份构造待确认事实；登记时间不参与身份，仅需满足事实的毫秒边界。 */
  public ExecutionExitFact expected(Instant registeredAt) {
    if (stage != ExecutionExitJournalStage.EXIT_PROOF) {
      throw new IllegalStateException("a prepared execution has no exit evidence");
    }
    return new ExecutionExitFact(
        identity, ExecutionExitState.UNCONFIRMED, registeredAt, null, null, null);
  }

  /** 执行在日志中的身份键；同一 execution 的所有阶段与证据共用一个文件。 */
  public UUID executionId() {
    return identity.executionId();
  }
}
