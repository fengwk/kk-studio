package fun.fengwk.kkstudio.harness.runtime.driver;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.ToolOutcomeAppender;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 全部 terminal 的 Tool sibling 批次写入历史；正常推进与 Stop 共用同一实现。 */
public final class ToolBatchHistory {

  private ToolBatchHistory() {}

  /**
   * 按 callIndex 追加 effects 与 ToolResult，再以 COMPLETED TURN_END(continueModel=true) 关闭该步骤，删除全部 child
   * 行并推进 Thread；最后由 Driver 用原 path 完成附加校验与私有状态清理。
   *
   * @param siblings 已锁定且全部 terminal、按 callIndex 升序的工具调用
   * @return 推进到 TURN_END 的 Thread
   */
  public static ThreadState complete(
      HarnessStore.Transaction tx,
      AgentDriver driver,
      ThreadState thread,
      EntryPath path,
      LockedDriverState driverState,
      List<ToolInvocation> siblings,
      Instant now) {
    return complete(tx, driver, thread, path, driverState, siblings, now, true);
  }

  /** Stop-only completion of siblings that never entered the invocation store. */
  public static ThreadState completeUnscheduled(
      HarnessStore.Transaction tx,
      AgentDriver driver,
      ThreadState thread,
      EntryPath path,
      LockedDriverState driverState,
      List<ToolInvocation> siblings,
      Instant now) {
    return complete(tx, driver, thread, path, driverState, siblings, now, false);
  }

  private static ThreadState complete(
      HarnessStore.Transaction tx,
      AgentDriver driver,
      ThreadState thread,
      EntryPath path,
      LockedDriverState driverState,
      List<ToolInvocation> siblings,
      Instant now,
      boolean persisted) {
    UUID sessionId = path.root().sessionId();
    UUID turnStartEntryId =
        path.openTurnStart()
            .orElseThrow(() -> new IllegalStateException("tool batch requires an open TURN_START"))
            .id();
    ImageInputTier imageInputTier =
        driverState.requireImageInputTier("tool batch for thread " + thread.id());
    UUID parentId = path.head().id();
    for (ToolInvocation sibling : siblings) {
      parentId =
          ToolOutcomeAppender.append(tx, sessionId, parentId, sibling, imageInputTier, now)
              .headEntryId();
    }
    UUID turnEndId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                turnEndId,
                sessionId,
                parentId,
                new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, true, null),
                now));
    if (persisted) {
      tx.tools().deleteByIds(siblings.stream().map(ToolInvocation::id).toList());
    }
    ThreadState advanced = thread.advanceHead(turnEndId, now);
    tx.threads().update(advanced);
    driver.completeToolBatch(
        thread, path, driverState, siblings, DriverCommits.of(tx, driver.id()));
    return advanced;
  }
}
