package fun.fengwk.kkstudio.harness.api.join;

import fun.fengwk.kkstudio.harness.api.job.JobTitles;

import java.time.Instant;
import java.util.Objects;

/**
 * 一次源命令接受后的不可变 join 凭据。执行终止边界冻结一次结果；父交付引用其 command sequence，不能从后续的子 Thread head 重新推导先前结果。
 *
 * <p>{@code terminalEntryId} 是本次执行终止时冻结的 terminal Entry（首次最终回答、不可继续失败/Stop 的收尾）；{@code
 * finalAnswerEntryId} 是可空的最终回答入口，绝不借用源输入应用之前的回答。{@code matched()} 由 {@code terminalEntryId} 判定。
 *
 * <p>{@code delivery} 决定结果交付方式；同一父子对至多存在一个未冻结 Join。
 */
public record ThreadJoin(
    Long invocationId,
    Long parentThreadId,
    Long childThreadId,
    long sourceCommandSequence,
    Integer maxTurns,
    long reminderTurn,
    Long terminalEntryId,
    Long finalAnswerEntryId,
    Long deliveryCommandSequence,
    Instant createdAt,
    Instant updatedAt,
    JoinDelivery delivery,
    String title,
    String toolCallId) {

  public ThreadJoin {
    if (invocationId != null && invocationId <= 0) {
      throw new IllegalArgumentException("invocationId must be positive");
    }
    if (parentThreadId != null && parentThreadId <= 0) {
      throw new IllegalArgumentException("parentThreadId must be positive");
    }
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    if (terminalEntryId != null && terminalEntryId <= 0) {
      throw new IllegalArgumentException("terminalEntryId must be positive");
    }
    if (finalAnswerEntryId != null && finalAnswerEntryId <= 0) {
      throw new IllegalArgumentException("finalAnswerEntryId must be positive");
    }
    title = JobTitles.normalize(title);
    if (toolCallId != null && (toolCallId.isBlank() || toolCallId.length() > 256)) {
      throw new IllegalArgumentException("toolCallId must contain 1 to 256 characters");
    }
    Objects.requireNonNull(invocationId, "invocationId");
    Objects.requireNonNull(childThreadId, "childThreadId");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(updatedAt, "updatedAt");
    Objects.requireNonNull(delivery, "delivery");
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    if (parentThreadId.equals(childThreadId)) {
      throw new IllegalArgumentException("join parent and child must differ");
    }
    if (sourceCommandSequence <= 0 || reminderTurn < 0) {
      throw new IllegalArgumentException("invalid join command/reminder");
    }
    if (maxTurns != null && maxTurns <= 0) {
      throw new IllegalArgumentException("maxTurns must be positive");
    }
    if (finalAnswerEntryId != null && terminalEntryId == null) {
      throw new IllegalArgumentException("a final answer entry requires a frozen terminal entry");
    }
    if (deliveryCommandSequence != null
        && (terminalEntryId == null || deliveryCommandSequence <= 0)) {
      throw new IllegalArgumentException("delivery requires a matched parent join");
    }
  }

  public boolean matched() {
    return terminalEntryId != null;
  }

  /** 冻结一次结果：{@code terminalEntryId} 必填，{@code finalAnswerEntryId} 可空。已匹配的 join 不可再次冻结。 */
  public ThreadJoin match(Long terminalEntryId, Long finalAnswerEntryId, Instant now) {
    if (matched()) {
      throw new IllegalArgumentException("join already matched");
    }
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        maxTurns,
        reminderTurn,
        Objects.requireNonNull(terminalEntryId, "terminalEntryId"),
        finalAnswerEntryId,
        null,
        createdAt,
        now,
        delivery,
        title,
        toolCallId);
  }

  public ThreadJoin delivered(long sequence, Instant now) {
    if (!matched() || deliveryCommandSequence != null) {
      throw new IllegalArgumentException("join not pending delivery");
    }
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        maxTurns,
        reminderTurn,
        terminalEntryId,
        finalAnswerEntryId,
        sequence,
        createdAt,
        now,
        delivery,
        title,
        toolCallId);
  }

  public ThreadJoin remind(long turn, Instant now) {
    if (matched() || turn <= reminderTurn) {
      throw new IllegalArgumentException("reminder must advance an unmatched join");
    }
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        maxTurns,
        turn,
        terminalEntryId,
        finalAnswerEntryId,
        deliveryCommandSequence,
        createdAt,
        now,
        delivery,
        title,
        toolCallId);
  }

  public static void validateTransition(ThreadJoin old, ThreadJoin next) {
    Objects.requireNonNull(old, "old");
    Objects.requireNonNull(next, "next");
    if (!old.invocationId.equals(next.invocationId)
        || !Objects.equals(old.parentThreadId, next.parentThreadId)
        || !old.childThreadId.equals(next.childThreadId)
        || old.sourceCommandSequence != next.sourceCommandSequence
        || !old.title.equals(next.title)
        || !Objects.equals(old.toolCallId, next.toolCallId)
        || !Objects.equals(old.maxTurns, next.maxTurns)
        || !old.createdAt.equals(next.createdAt)
        || next.reminderTurn < old.reminderTurn
        || old.delivery != next.delivery
        || (old.matched()
            && (!Objects.equals(old.terminalEntryId, next.terminalEntryId)
                || !Objects.equals(old.finalAnswerEntryId, next.finalAnswerEntryId)))
        || (old.deliveryCommandSequence != null
            && !old.deliveryCommandSequence.equals(next.deliveryCommandSequence))
        || (old.matched() && next.reminderTurn != old.reminderTurn)) {
      throw new IllegalArgumentException("join durable identity or receipt cannot change");
    }
    if (next.delivery == JoinDelivery.NOTIFY_PARENT
        && next.matched()
        && next.deliveryCommandSequence == null) {
      throw new IllegalArgumentException(
          "a matched NOTIFY_PARENT join requires a delivery command sequence");
    }
  }
}
