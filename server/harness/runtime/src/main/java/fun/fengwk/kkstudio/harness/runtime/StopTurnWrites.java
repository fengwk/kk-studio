package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.OpenTurn;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.BuiltinTools;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryNormalization;
import fun.fengwk.kkstudio.harness.runtime.thread.NotificationHistory;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;
import fun.fengwk.kkstudio.harness.spi.driver.ToolOutcomeAppender;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Stop 的 durable 写入：在途 Turn 正常闭合，无模型停止写非模型 STOP 控制边界，并物化排队中的系统通知。
 *
 * <p>这里只构造 Entry / Command / Tool 行；加锁、状态分类、Join 结算与回执由 {@link StopControl} 编排。所有方法都假定调用方已按 {@code
 * HarnessStore} 的规范锁序持有 Commands / Driver / Tool / Work 行锁，且不得在此新增行锁。
 */
final class StopTurnWrites {

  private static final String CANCELLED_MESSAGE = "Cancelled by user";
  private static final ToolInvocationError TOOL_CANCELLED_ERROR =
      new ToolInvocationError(
          "USER_STOP", "Stopped by user; no further execution or deliverable result is available");
  private static final ToolInvocationError TOOL_UNKNOWN_ERROR =
      new ToolInvocationError(
          "USER_STOP_UNCERTAIN", "Stopped by user while the tool execution outcome was uncertain");
  private static final ToolInvocationError TOOL_ACCESS_REVOKED_ERROR =
      new ToolInvocationError("ACCESS_REVOKED", "Access was revoked while the tool was running");
  private static final ToolInvocationError TOOL_ACCESS_REVOKED_UNKNOWN_ERROR =
      new ToolInvocationError(
          "ACCESS_REVOKED_UNCERTAIN", "Access was revoked while the tool outcome was uncertain");

  private StopTurnWrites() {}

  /** 单个节点收敛后的状态与其停止边界（无自有停止边界的共享 open Turn 分支为空）。 */
  record NodeStop(ThreadState thread, UUID stopBoundaryEntryId) {}

  record MaterializedNotifications(UUID headEntryId, long inputThroughSequence) {}

  /**
   * 空闲（无 live Invocation）Stop：不伪造 TURN_START/TURN_END。本 Thread 开放压缩区间先以 COMPACTION_END(STOPPED)
   * 关闭再以 STOP 承载停止边界；可合法收尾的 open Turn 在其内部以 TURN_END(STOPPED) 正常关闭并作为停止边界；其余无模型停止写单个非模型 {@code
   * STOP} 控制 Entry 作为停止边界与回执锚点，同事务把 head 推进到该边界、恰好递增一次 version、把执行控制置为 STOPPED。共享 open Turn
   * 仅在有排队通知时在本分支做 history cut 再写 STOP 控制 Entry。
   */
  static NodeStop stopIdle(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      List<ThreadCommand> queuedNotifications,
      Instant now,
      TurnEndReason reason) {
    Optional<OpenTurn> openTurn = path.openTurn();
    if (isForeignOpenTurn(path, thread.id())) {
      if (queuedNotifications.isEmpty()) {
        return new NodeStop(touchVersionAsStopped(tx, thread, now), null);
      }
      // 仅在当前分支补 history cut，不改变原 owner 的 head 或执行状态；通知放在切断后的回合之间，最后写纯停止边界。
      EntryPath normalized = normalizeOpenTurn(tx, path, now);
      MaterializedNotifications notifications =
          appendQueuedNotifications(tx, thread, normalized.head().id(), queuedNotifications, now);
      EntryPath withNotifications = tx.entries().loadPath(notifications.headEntryId());
      return appendStopControlBoundary(
          tx, thread, withNotifications, now, notifications.inputThroughSequence(), reason);
    }
    EntryPath base = path;
    if (openTurn.isEmpty()
        && path.openCompactionStart()
            .map(
                entry ->
                    entry.payload() instanceof CompactionStartPayload start
                        && thread.id().equals(start.ownerThreadId()))
            .orElse(false)) {
      Entry openCompaction = path.openCompactionStart().orElseThrow();
      UUID compactionEndId = tx.nextId();
      Entry compactionEnd =
          new Entry(
              compactionEndId,
              thread.sessionId(),
              path.head().id(),
              new CompactionEndPayload(openCompaction.id(), TurnEndOutcome.STOPPED, false, reason),
              now);
      tx.entries().insert(compactionEnd);
      List<Entry> entries = new ArrayList<>(path.entries());
      entries.add(compactionEnd);
      base = new EntryPath(entries);
    } else if (openTurn.isPresent()) {
      OpenTurn turn = openTurn.get();
      HistoryNormalization.StopClose close = HistoryNormalization.stopClose(turn);
      if (close != HistoryNormalization.StopClose.HISTORY_CUT) {
        // 本 Thread 的 open Turn 已不可能再被模型推进，但前缀足以按 STOPPED 合法关闭：已有完整 assistant 结果就直接复用它，
        // 尚无 assistant 结果才追加取消屏障；既不新增第二个 TURN_START，也不伪造模型完成。
        return closeOwnOpenTurnAsStopped(tx, thread, path, turn.start(), close, now, reason);
      }
      // 前缀不能按 STOPPED 关闭（尚无输入的空 INPUT Turn）：先按 history cut 语义收尾，再以非模型 STOP 控制 Entry 承载停止事实。
      base = normalizeOpenTurn(tx, path, now);
    }
    return appendStopControlBoundary(tx, thread, base, now, thread.inputThroughSequence(), reason);
  }

  /** 本 Thread 拥有、且无 live Invocation 的 open Turn：在其内部收尾，绝不新增 TURN_START。 */
  private static NodeStop closeOwnOpenTurnAsStopped(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      Entry openTurn,
      HistoryNormalization.StopClose close,
      Instant now,
      TurnEndReason reason) {
    UUID sessionId = path.root().sessionId();
    UUID parentId = path.head().id();
    if (close == HistoryNormalization.StopClose.APPEND_CANCEL_BARRIER) {
      parentId = insertCancelBarrier(tx, sessionId, parentId, now, reason);
    }
    return closeStopped(
        tx, thread, parentId, openTurn.id(), now, thread.inputThroughSequence(), reason);
  }

  /** 按既有 history cut 语义收尾当前分支的 open Turn，并返回收尾后的 EntryPath。 */
  private static EntryPath normalizeOpenTurn(
      HarnessStore.Transaction tx, EntryPath path, Instant now) {
    List<Entry> suffix = HistoryNormalization.suffix(path, tx::nextId, now);
    for (Entry entry : suffix) {
      tx.entries().insert(entry);
    }
    return tx.entries().loadPath(suffix.getLast().id());
  }

  /** 写入非模型 {@link StopPayload} 停止边界，并把 Thread 推进到该 Entry（version 严格 +1）。 */
  private static NodeStop appendStopControlBoundary(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      Instant now,
      long inputThroughSequence,
      TurnEndReason reason) {
    UUID stopEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                stopEntryId,
                thread.sessionId(),
                path.head().id(),
                new StopPayload(reason, thread.id()),
                now));
    ThreadState stopped = advanceStopped(thread, stopEntryId, inputThroughSequence, now);
    tx.threads().update(stopped);
    return new NodeStop(stopped, stopEntryId);
  }

  /** 以 TURN_END(STOPPED) 关闭指定 Turn，并把 Thread 推进到该边界。 */
  private static NodeStop closeStopped(
      HarnessStore.Transaction tx,
      ThreadState thread,
      UUID parentId,
      UUID turnStartEntryId,
      Instant now,
      long inputThroughSequence,
      TurnEndReason reason) {
    UUID turnEndId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                turnEndId,
                thread.sessionId(),
                parentId,
                new TurnEndPayload(turnStartEntryId, TurnEndOutcome.STOPPED, false, reason),
                now));
    ThreadState stopped = advanceStopped(thread, turnEndId, inputThroughSequence, now);
    tx.threads().update(stopped);
    return new NodeStop(stopped, turnEndId);
  }

  /** 取消屏障 Entry：ASSISTANT_ERROR(CANCELLED)，不携 provider replay state。 */
  private static UUID insertCancelBarrier(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID parentId,
      Instant now,
      TurnEndReason reason) {
    UUID barrierId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                barrierId,
                sessionId,
                parentId,
                new AssistantErrorPayload(
                    new AssistantError(AssistantError.CANCELLED_CODE, cancelMessage(reason)), null),
                now));
    return barrierId;
  }

  static boolean isOwnedBy(Entry openTurn, UUID threadId) {
    return openTurn.payload() instanceof TurnStartPayload start
        && threadId.equals(start.ownerThreadId());
  }

  private static ThreadState touchVersionAsStopped(
      HarnessStore.Transaction tx, ThreadState thread, Instant now) {
    if (thread.executionControl().isStopped()) {
      return thread;
    }
    ThreadState stopped = advanceStopped(thread, thread.headEntryId(), now);
    tx.threads().update(stopped);
    return stopped;
  }

  static boolean isForeignOpenTurn(EntryPath path, UUID threadId) {
    return path.openTurnStart().filter(turn -> !isOwnedBy(turn, threadId)).isPresent();
  }

  /** pending 模型续作的纯控制停止边界：不启动 CONTINUATION Turn，STOP 控制 Entry 终止续写义务。 */
  static NodeStop stopContinuation(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      Instant now,
      TurnEndReason reason) {
    return appendStopControlBoundary(tx, thread, path, now, thread.inputThroughSequence(), reason);
  }

  /** 活动 generation 的停止边界：由 Driver 提供 barrier，缺失时只允许复用已有 assistant 结果。 */
  static NodeStop stopGeneration(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      DriverStopResult driverStop,
      Instant now,
      TurnEndReason reason) {
    OpenTurn openTurn =
        path.openTurn()
            .orElseThrow(() -> new IllegalStateException("model stop requires an open TURN_START"));
    Entry turn = openTurn.start();
    UUID barrierId = driverStop.barrierEntryId();
    if (barrierId == null) {
      if (!isOwnedBy(turn, thread.id())
          || HistoryNormalization.stopClose(openTurn)
              != HistoryNormalization.StopClose.REUSE_ASSISTANT_RESULT) {
        throw new IllegalStateException(
            "active driver generation must provide a stop barrier for thread " + thread.id());
      }
      barrierId = path.head().id();
    }
    return closeStopped(
        tx, thread, barrierId, turn.id(), now, thread.inputThroughSequence(), reason);
  }

  /** 活动 Tool batch 的结果收敛：每个 sibling 落成终态 ToolResult，并删除 child 行。 */
  static UUID settleTools(
      HarnessStore.Transaction tx,
      EntryPath path,
      ThreadContext.ToolActive active,
      ImageInputTier imageInputTier,
      Instant now,
      TurnEndReason reason) {
    ToolInvocationError cancelledError =
        reason == TurnEndReason.ACCESS_REVOKED ? TOOL_ACCESS_REVOKED_ERROR : TOOL_CANCELLED_ERROR;
    ToolInvocationError unknownError =
        reason == TurnEndReason.ACCESS_REVOKED
            ? TOOL_ACCESS_REVOKED_UNKNOWN_ERROR
            : TOOL_UNKNOWN_ERROR;
    UUID parentId = active.assistant().id();
    for (ToolInvocation sibling : active.siblings()) {
      ToolInvocation terminal =
          switch (sibling.status()) {
            case WAITING_APPROVAL, WAITING_INPUT, READY -> sibling.cancel(cancelledError, now);
            case RUNNING -> BuiltinTools.TASK.equals(sibling.call().toolName())
                ? sibling.cancel(cancelledError, now)
                : sibling.unknown(unknownError, now);
            case SUCCEEDED, FAILED, CANCELLED, UNKNOWN -> sibling;
          };
      ToolOutcomeAppender.Applied applied =
          ToolOutcomeAppender.append(
              tx, path.root().sessionId(), parentId, terminal, imageInputTier, now);
      parentId = applied.headEntryId();
    }
    tx.tools().deleteByIds(active.siblings().stream().map(ToolInvocation::id).toList());
    return parentId;
  }

  static NodeStop stopTools(
      HarnessStore.Transaction tx,
      ThreadState thread,
      EntryPath path,
      UUID parentId,
      Instant now,
      TurnEndReason reason) {
    UUID turnStartEntryId =
        path.openTurnStart()
            .orElseThrow(() -> new IllegalStateException("tool stop requires an open TURN_START"))
            .id();
    return closeStopped(
        tx, thread, parentId, turnStartEntryId, now, thread.inputThroughSequence(), reason);
  }

  /** 把 Thread 置为 STOPPED 并推进 head；输入水位、nextCommandSequence 不变，version 严格 +1。 */
  static ThreadState advanceStopped(ThreadState thread, UUID headEntryId, Instant now) {
    return advanceStopped(thread, headEntryId, thread.inputThroughSequence(), now);
  }

  private static ThreadState advanceStopped(
      ThreadState thread, UUID headEntryId, long inputThroughSequence, Instant now) {
    ThreadState next =
        new ThreadState(
            thread.id(),
            thread.sessionId(),
            thread.parentThreadId(),
            headEntryId,
            thread.creationRequestHash(),
            thread.name(),
            thread.rootThreadId(),
            thread.yoloEnabledBy(),
            thread.kind(),
            thread.maxOutputTokens(),
            ThreadExecutionControl.STOPPED,
            inputThroughSequence,
            thread.nextCommandSequence(),
            Math.addExact(thread.version(), 1L),
            thread.createdAt(),
            now);
    ThreadState.validateTransition(thread, next);
    return next;
  }

  /**
   * 停止节点时保留已排队的系统通知：按 sequence 升序物化为历史 {@link NotificationPayload} Entry，并把命令标记为已应用（应用坐标指向 自身
   * Entry），输入水位同步覆盖这些已物化通知；不唤醒模型。STOPPED 节点上的通知只作为历史输入，待显式新输入恢复后的下一个 INPUT 接纳。返回推进 head 后的 STOPPED
   * Thread。
   */
  static ThreadState materializeQueuedNotifications(
      HarnessStore.Transaction tx,
      ThreadState thread,
      List<ThreadCommand> notifications,
      Instant now) {
    if (notifications.isEmpty()) {
      return thread;
    }
    MaterializedNotifications materialized =
        appendQueuedNotifications(tx, thread, thread.headEntryId(), notifications, now);
    ThreadState advanced =
        thread.advanceHeadAndInputThroughSequence(
            materialized.headEntryId(), materialized.inputThroughSequence(), now);
    tx.threads().update(advanced);
    return advanced;
  }

  private static MaterializedNotifications appendQueuedNotifications(
      HarnessStore.Transaction tx,
      ThreadState thread,
      UUID head,
      List<ThreadCommand> notifications,
      Instant now) {
    long inputThroughSequence =
        Math.max(thread.inputThroughSequence(), notifications.getLast().sequence());
    return new MaterializedNotifications(
        NotificationHistory.append(tx, thread.sessionId(), head, notifications, now),
        inputThroughSequence);
  }

  private static String cancelMessage(TurnEndReason reason) {
    return reason == TurnEndReason.ACCESS_REVOKED ? "Access revoked" : CANCELLED_MESSAGE;
  }
}
