package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinOutcome;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionJobs;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionResultEvaluator;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinProjector;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * owner 自己开放的 COMPACTION_START 协调区间的结算：把摘要子执行的 Join 结果写入区间并以 COMPACTION_END 关闭。
 *
 * <p>摘要成功则写入 COMPACTION 结果；仅任务内压缩成功关闭后机械续作 owner 模型（由后续真实 CONTINUATION Turn 承载）；子执行取消或失败则落
 * AssistantErrorPayload。此处不含锁获取，调用方必须已持有该 Thread 行锁与 Claim。
 */
final class OwnerTurnSettlement {

  private final DriverRegistry driverRegistry;

  OwnerTurnSettlement(DriverRegistry driverRegistry) {
    this.driverRegistry = driverRegistry;
  }

  /** owner 自己的开放 COMPACTION_START 正在等待的摘要子执行；其它区间与原生压缩返回 null。 */
  static CompactionStart awaitedSummary(ThreadState thread, CompactionStartPayload start) {
    return start.ownerThreadId().equals(thread.id())
            && start.compaction().joinInvocationId() != null
        ? start.compaction()
        : null;
  }

  /** 子执行的 Join 匹配后评估摘要并推进 owner 历史，子执行失败则落 AssistantErrorPayload；尚未匹配时只完成 claim 继续等待。 */
  void settle(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      CompactionStart start,
      Entry openCompaction,
      Instant now) {
    ThreadJoin join = tx.joins().find(start.joinInvocationId()).orElseThrow();
    if (!join.matched()) {
      WorkClaims.complete(tx, claim);
      return;
    }
    ThreadJoinReceipt receipt =
        ThreadJoinProjector.INSTANCE
            .project(tx, join)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "matched compaction join produced no receipt: " + join.invocationId()));
    EntryPayload resultPayload = resultPayload(tx, join, receipt);
    if (resultPayload instanceof CompactionPayload summary) {
      resultPayload =
          CompactionJobs.append(
              summary,
              tx.joins().loadIncompleteChildren(thread.id()),
              tx.shellJobs().loadUnfinished(thread.id()));
    }
    TurnEndOutcome outcome = outcomeOf(resultPayload, receipt);
    boolean continueModel =
        outcome == TurnEndOutcome.COMPLETED && start.trigger() != CompactionTrigger.USER_REQUEST;
    UUID resultEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                resultEntryId, path.root().sessionId(), path.head().id(), resultPayload, now));
    TurnEndReason reason =
        outcome == TurnEndOutcome.FAILED
            ? TurnEndReason.TURN_FAILED
            : outcome == TurnEndOutcome.STOPPED ? TurnEndReason.USER_STOP : null;
    UUID compactionEndId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                compactionEndId,
                path.root().sessionId(),
                resultEntryId,
                new CompactionEndPayload(openCompaction.id(), outcome, continueModel, reason),
                now));
    ThreadState advanced = thread.advanceHead(compactionEndId, now);
    tx.threads().update(advanced);
    requestNextWork(tx, claim, advanced, compactionEndId, outcome, continueModel, now);
  }

  /** 把 Join 结果折成一个结果 payload：取消 / 失败落 AssistantError，成功落压缩评估结果。 */
  private static EntryPayload resultPayload(
      HarnessStore.Transaction tx, ThreadJoin join, ThreadJoinReceipt receipt) {
    if (receipt.outcome() == ThreadJoinOutcome.CANCELLED) {
      return new AssistantErrorPayload(
          new AssistantError(AssistantError.CANCELLED_CODE, "compaction branch was stopped"), null);
    }
    if (receipt.outcome() != ThreadJoinOutcome.COMPLETED) {
      String errorMessage =
          receipt.error() != null ? receipt.error() : "compaction child thread failed";
      return new AssistantErrorPayload(new AssistantError("COMPACTION_FAILED", errorMessage), null);
    }
    int maxOutputTokens = tx.threads().find(join.childThreadId()).orElseThrow().maxOutputTokens();
    return CompactionResultEvaluator.evaluate(
        receipt.report(), finalAnswerMetadata(tx, join), maxOutputTokens);
  }

  private static TurnEndOutcome outcomeOf(EntryPayload resultPayload, ThreadJoinReceipt receipt) {
    if (receipt.outcome() == ThreadJoinOutcome.CANCELLED) {
      return TurnEndOutcome.STOPPED;
    }
    return resultPayload instanceof CompactionPayload
        ? TurnEndOutcome.COMPLETED
        : TurnEndOutcome.FAILED;
  }

  /** 子执行最终答案的 assistant 元数据；任一侧缺失时为 null。 */
  private static AssistantMessageMetadata finalAnswerMetadata(
      HarnessStore.Transaction tx, ThreadJoin join) {
    if (join.terminalEntryId() == null || join.finalAnswerEntryId() == null) {
      return null;
    }
    EntryPath childPath = tx.entries().loadPath(join.terminalEntryId());
    for (Entry entry : childPath.entries()) {
      if (entry.id().equals(join.finalAnswerEntryId())
          && entry.payload() instanceof MessagePayload message) {
        return message.assistantMetadata();
      }
    }
    return null;
  }

  /** 结算后按排队需求或机械续作请求下一次 THREAD 工作。 */
  private void requestNextWork(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState advanced,
      UUID compactionEndId,
      TurnEndOutcome outcome,
      boolean continueModel,
      Instant now) {
    boolean stopped = advanced.executionControl().isStopped();
    List<ThreadCommand> queued = tx.commands().loadQueued(advanced.id());
    boolean hasQueuedDemand = ThreadInputDemand.hasQueuedDemand(queued);
    EntryPath endPath = tx.entries().loadPath(compactionEndId);
    boolean compactionCancelled = outcome == TurnEndOutcome.STOPPED;
    boolean mechanicalWake = !stopped && outcome == TurnEndOutcome.COMPLETED && continueModel;
    boolean requestThread =
        !compactionCancelled && ((hasQueuedDemand && !stopped) || mechanicalWake);
    if (mechanicalWake) {
      ThreadLifecycleCoordinator.remindSoftBudgetIfDue(tx, advanced, endPath, now);
    }
    if (outcome == TurnEndOutcome.FAILED && !requestThread) {
      ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
          tx, advanced, compactionEndId, null, now, false, driverRegistry);
    }
    // final fence 最后执行：损失抛内部信号整事务回滚，绝无带 mutation 的 LOST 提交。
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    // 先推进 wakeVersion 再 complete：既有 Work 行被保留，而不是删除后重建。
    if (requestThread) {
      tx.work().request(new WorkTarget(WorkTargetType.THREAD, advanced.id()));
    }
    tx.work().complete(claim);
  }
}
