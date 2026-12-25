package fun.fengwk.kkstudio.harness.api;

import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;

import java.util.Objects;
import java.util.UUID;

/**
 * 统一的 Agent 创建请求（子代理 task、插件 Prompt 任务与压缩共用）：一次「创建（或续用）Agent Thread + 一条输入 + 票据」的全部事实。
 *
 * <p>身份由调用方预分配以保证幂等：新建 Thread 需要 {@code sessionId} 与 {@code threadId}；续用既有 Thread（task 的 {@code
 * thread_id} 续接、控制器绑定的稳定 Thread）时 {@code sessionId} 为 null，{@code threadId} 指向既有 Thread 并由 {@code
 * continuation} 给出精确 cursor，其创建来源与约束沿用创建时的冻结事实。{@code ticketId} 是票据（Join）的 invocation id，{@code
 * requestHash} 是票据的请求指纹。
 *
 * <p>{@code parentThreadId} 为空表示执行根（票据只冻结回执）；非空表示子 Thread，其有效约束是 {@code constraints} 与父约束的合并。{@code
 * delivery} 为 {@link JoinDelivery#NOTIFY_PARENT} 时必须给出父 Thread 当前的 head 作为准入 cursor；该交付计入子任务并发额度。
 *
 * @param settings 新 Thread 的 root settings
 * @param command 本条输入命令
 */
public record SpawnRequest(
    UUID threadId,
    UUID sessionId,
    BranchSettings settings,
    NewThreadCommand command,
    UUID parentThreadId,
    UUID expectedParentHeadEntryId,
    Continuation continuation,
    ThreadConstraints constraints,
    ThreadKind kind,
    JoinDelivery delivery,
    Budget budget,
    UUID ticketId,
    String requestHash,
    SameSessionBranch sameSessionBranch,
    String title,
    String toolCallId) {

  public SpawnRequest(
      UUID threadId,
      UUID sessionId,
      BranchSettings settings,
      NewThreadCommand command,
      UUID parentThreadId,
      UUID expectedParentHeadEntryId,
      Continuation continuation,
      ThreadConstraints constraints,
      ThreadKind kind,
      JoinDelivery delivery,
      Budget budget,
      UUID ticketId,
      String requestHash,
      String title,
      String toolCallId) {
    this(
        threadId,
        sessionId,
        settings,
        command,
        parentThreadId,
        expectedParentHeadEntryId,
        continuation,
        constraints,
        kind,
        delivery,
        budget,
        ticketId,
        requestHash,
        null,
        title,
        toolCallId);
  }

  public SpawnRequest {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(command, "command");
    Objects.requireNonNull(constraints, "constraints");
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(delivery, "delivery");
    Objects.requireNonNull(budget, "budget");
    Objects.requireNonNull(ticketId, "ticketId");
    if (kind == ThreadKind.USER) {
      throw new IllegalArgumentException("user-created threads are accepted via submitTurn");
    }
    requestHash = Sha256.requireHex(requestHash, "requestHash");
    if ((continuation == null) == (sessionId == null)) {
      throw new IllegalArgumentException(
          "a new thread needs a sessionId and a continued thread must not carry one");
    }
    if (sameSessionBranch != null
        && (continuation != null
            || parentThreadId == null
            || kind != ThreadKind.COMPACTION
            || delivery != JoinDelivery.SETTLE_OWNER_TURN)) {
      throw new IllegalArgumentException(
          "same-session branch spawn requires a COMPACTION child settled on its owner turn");
    }
    if ((delivery == JoinDelivery.RECEIPT_ONLY) != (parentThreadId == null)) {
      throw new IllegalArgumentException("only a parentless ticket is receipt-only");
    }
    boolean requiresParentHead = delivery == JoinDelivery.NOTIFY_PARENT;
    if (requiresParentHead != (expectedParentHeadEntryId != null)) {
      throw new IllegalArgumentException("subagent tickets require the parent head cursor");
    }
  }

  /** Same-Session BRANCH source boundary for a COMPACTION child. */
  public record SameSessionBranch(UUID startEntryId) {
    public SameSessionBranch {
      Objects.requireNonNull(startEntryId, "startEntryId");
    }
  }

  /** 续用既有 Thread 的精确 cursor（head 与下一条 command sequence）。 */
  public record Continuation(UUID expectedHeadEntryId, long expectedNextCommandSequence) {
    public Continuation {
      Objects.requireNonNull(expectedHeadEntryId, "expectedHeadEntryId");
      if (expectedNextCommandSequence <= 0) {
        throw new IllegalArgumentException("expectedNextCommandSequence must be positive");
      }
    }
  }

  /** 票据预算：{@code maxTurns} 是本次输入的软 turn 预算（可空）；其余是准入上限——执行树深度、同一父 Thread 的未完成计额票据数、全局未完成计额票据数。 */
  public record Budget(
      Integer maxTurns, int maxDepth, int maxConcurrentChildren, int maxConcurrentThreads) {

    public Budget {
      if (maxTurns != null && maxTurns <= 0) {
        throw new IllegalArgumentException("maxTurns must be positive");
      }
      if (maxDepth < 1 || maxConcurrentChildren < 1 || maxConcurrentThreads < 1) {
        throw new IllegalArgumentException("admission limits must be positive");
      }
    }

    /** 不设任何准入上限（不计额票据使用）。 */
    public static Budget unlimited() {
      return new Budget(null, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }
  }
}
