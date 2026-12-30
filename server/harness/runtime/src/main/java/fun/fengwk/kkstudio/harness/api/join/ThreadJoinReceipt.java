package fun.fengwk.kkstudio.harness.api.join;

import java.util.Objects;

/**
 * 从已匹配的不可变 ThreadJoin 投影出的只读结果凭据。
 *
 * <p>包含本次委派的调用身份、子线程 ID、终态，以及本次执行在子线程中产出的完整报告、部分结果或错误详情。
 */
public record ThreadJoinReceipt(
    Long invocationId,
    Long childThreadId,
    ThreadJoinOutcome outcome,
    String report,
    String partialResult,
    String error) {

  public ThreadJoinReceipt {
    if (invocationId != null && invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(childThreadId, "childThreadId");
    Objects.requireNonNull(outcome, "outcome");
  }
}
