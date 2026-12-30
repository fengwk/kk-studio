package fun.fengwk.kkstudio.harness.api.thread;

import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次 Stop 在单个 Thread 上留下的持久回执。
 *
 * <p>回执记录该节点自己的停止边界 {@code stopBoundaryEntryId}（纯停止的 STOP 控制 Entry 或收尾在途 Turn 的 STOPPED TURN_END；
 * 无自有边界时为空）与被取消的命令数量；{@code cancelledInputs} 只含人工 {@code USER_MESSAGE} 且按 sequence 升序，供前端恢复草稿。回执身份
 * {@code (threadId, stopRequestId)} 不可重用：重放旧 stopRequestId 返回同一回执， 不影响后来启动的新工作。
 *
 * <p>{@code actorId} 与 {@code controlId} 只在首次显式指定目标的 root 回执上成对非空（目标 actor 与目标控制 ID）； 系统/级联停止与 非
 * root 回执均为 null。
 */
public record StoppedThreadReceipt(
    Long threadId,
    UUID stopRequestId,
    Long stopBoundaryEntryId,
    int cancelledCommandCount,
    List<CancelledThreadInput> cancelledInputs,
    JobCancelReason cancelReason,
    @Nullable Long actorId,
    @Nullable Long controlId) {

  public StoppedThreadReceipt {
    if (threadId != null && threadId <= 0) {
      throw new IllegalArgumentException("threadId must be positive");
    }
    if (stopBoundaryEntryId != null && stopBoundaryEntryId <= 0) {
      throw new IllegalArgumentException("stopBoundaryEntryId must be positive");
    }
    if (actorId != null && actorId <= 0) {
      throw new IllegalArgumentException("actorId must be positive");
    }
    if (controlId != null && controlId <= 0) {
      throw new IllegalArgumentException("controlId must be positive");
    }
    threadId = Objects.requireNonNull(threadId, "threadId");
    stopRequestId = Objects.requireNonNull(stopRequestId, "stopRequestId");
    if (cancelledCommandCount < 0) {
      throw new IllegalArgumentException("cancelledCommandCount must not be negative");
    }
    cancelledInputs = List.copyOf(Objects.requireNonNull(cancelledInputs, "cancelledInputs"));
    Objects.requireNonNull(cancelReason, "cancelReason");
    if ((actorId == null) != (controlId == null)) {
      throw new IllegalArgumentException(
          "stop target actorId and controlId must be both null or both non-null");
    }
    long previous = 0L;
    for (CancelledThreadInput input : cancelledInputs) {
      if (input.sequence() <= previous) {
        throw new IllegalArgumentException("cancelledInputs sequences must be strictly increasing");
      }
      previous = input.sequence();
    }
    if (cancelledInputs.size() > cancelledCommandCount) {
      throw new IllegalArgumentException(
          "cancelledInputs count must not exceed cancelledCommandCount");
    }
  }
}
