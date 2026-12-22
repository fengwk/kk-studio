package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.prompt.PromptRenderer;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionTurns;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinCompletion;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadActivityEvaluator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 执行终止边界上的 Join 冻结与父 Thread 通知交付，以及短预算提醒物化。
 *
 * <p>普通终止（最终回答 / 不可继续失败）只有在源输入已应用、且本 Thread 收敛（无未完成的直接子 Join、无待处理输入、无未确认执行）时才冻结 Join；Stop
 * 结算允许纳入尚未应用的源命令，但仍要求同一收敛事实。冻结结果与父通知在同一事务提交；终态 Entry 已先物化时，可在最后一次退出确认的事务中补结算。父 Thread 为 STOPPED
 * 时通知直接固化到历史而不唤醒模型。
 */
public final class ThreadLifecycleCoordinator {

  public static final String DEFAULT_MAX_TURNS_REMINDER_TEXT =
      PromptRenderer.render("fun/fengwk/kkstudio/harness/prompts/messages/task-budget.md", Map.of())
          .stripTrailing();
  public static final String DEFAULT_MAX_TURNS_REMINDER_TAG = "task-budget";

  /** 无状态协调器：所有操作都以显式事务句柄与显式时钟驱动。 */
  public ThreadLifecycleCoordinator() {}

  /**
   * 获取指定 Thread 所在执行树的根锁，并按规范锁序锁定该 Thread 与其直接父 Thread 的 Session（KEY SHARE）和 Thread（FOR UPDATE）。
   *
   * <p>ThreadProcessor 的跨 Thread 写入只有 Join 父交付：只涉及自身与不可变的 {@code parentThreadId}。取得树锁后必须重新读取
   * Thread，不能复用 {@link ThreadTreeLocks#lockForThread} 返回的加锁前快照：并发的深删除可能在树锁等待期间提交，此时按合法缺失处理。
   *
   * @param tx 当前事务句柄，不能为 null
   * @param threadId 目标线程 ID，不能为 null
   * @return 目标线程锁定后的当前状态，若目标或其直接父 Session/Thread 不存在或被并发删除则返回 null
   */
  public static ThreadState lockThreadWithParent(HarnessStore.Transaction tx, UUID threadId) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(threadId, "threadId");
    ThreadTreeLocks.lockForThread(tx, threadId);
    ThreadState thread = tx.threads().find(threadId).orElse(null);
    if (thread == null) {
      // 目标线程在取得树锁前已被并发删除：合法缺失，不抛异常也不重试。
      return null;
    }
    List<ThreadState> snapshots = new ArrayList<>(2);
    snapshots.add(thread);
    if (thread.parentThreadId() != null) {
      ThreadState parent = tx.threads().find(thread.parentThreadId()).orElse(null);
      if (parent == null) {
        return null;
      }
      snapshots.add(parent);
    }
    List<UUID> sessionIds =
        snapshots.stream()
            .map(ThreadState::sessionId)
            .distinct()
            .sorted(UuidOrder.COMPARATOR)
            .toList();
    for (UUID sessionId : sessionIds) {
      if (tx.sessions().lockForKeyShare(sessionId).isEmpty()) {
        return null;
      }
    }
    List<ThreadState> sortedThreads =
        snapshots.stream()
            .sorted((left, right) -> UuidOrder.COMPARATOR.compare(left.id(), right.id()))
            .toList();
    ThreadState lockedTarget = null;
    for (ThreadState snapshot : sortedThreads) {
      ThreadState locked = tx.threads().lock(snapshot.id()).orElse(null);
      if (locked == null) {
        return null;
      }
      if (locked.id().equals(threadId)) {
        lockedTarget = locked;
      }
    }
    return lockedTarget;
  }

  /**
   * 在执行终止边界冻结本次 Thread 上尚未完成的 Join，并向父 Thread 交付系统通知。
   *
   * <p>普通终止（{@code includeUnappliedSource == false}）只在该 Thread 收敛时结算：源输入已应用、没有未完成的直接子 Join
   * 且没有待处理输入；否则保留未匹配 Join，等待后续真实输入或子结算再次到达终止边界。Stop 结算（{@code includeUnappliedSource ==
   * true}）允许纳入尚未应用的源命令，但仍通过同一收敛判据。
   *
   * @param tx 当前事务句柄，不能为 null
   * @param child 已锁定且刚到达终止边界的子 Thread
   * @param terminalEntryId 冻结的终态 Entry（最终回答的 TURN_END、不可继续失败或 Stop 收尾），不能为 null
   * @param finalAnswerEntryId 可空最终回答入口；不借用源输入之前的回答
   * @param now 当前时间
   * @param includeUnappliedSource true 表示 Stop 场景：源输入被执行前取消也算本次结算；普通终止只结算已应用源输入的 Join
   */
  public static void matchAndDeliverTerminalJoins(
      HarnessStore.Transaction tx,
      ThreadState child,
      UUID terminalEntryId,
      UUID finalAnswerEntryId,
      Instant now,
      boolean includeUnappliedSource) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(child, "child");
    Objects.requireNonNull(terminalEntryId, "terminalEntryId");
    Objects.requireNonNull(now, "now");
    List<ThreadJoin> incomplete = tx.joins().loadIncomplete(child.id());
    if (incomplete.isEmpty()) {
      return;
    }
    if (!isQuiescent(tx, child)) {
      // 本次终态不是委派收敛点：子执行还欠未完成的直接子 Join 或待处理输入，只保留未匹配 Join，
      // 不向父结算、不自唤醒忙轮询；后续真实输入/子结算路径会再次到达终止边界。
      return;
    }
    List<ThreadJoin> notifyMatches = new ArrayList<>(incomplete.size());
    List<ThreadJoin> settleMatches = new ArrayList<>();
    for (ThreadJoin join : incomplete) {
      if (!includeUnappliedSource) {
        ThreadCommand source =
            tx.commands().find(join.childThreadId(), join.sourceCommandSequence()).orElse(null);
        if (source == null || source.appliedEntryId() == null) {
          // 输入尚未应用时，回合完成不能结算该 Join。
          continue;
        }
      }
      ThreadJoin current = join.match(terminalEntryId, finalAnswerEntryId, now);
      switch (current.delivery()) {
        case NOTIFY_PARENT -> notifyMatches.add(current);
        case SETTLE_OWNER_TURN, SETTLE_TOOL_RESULT -> {
          tx.joins().update(current);
          settleMatches.add(current);
        }
        case RECEIPT_ONLY -> tx.joins().update(current);
      }
    }
    if (!notifyMatches.isEmpty()) {
      deliverMatchedJoins(tx, notifyMatches, now);
    }
    if (!settleMatches.isEmpty()) {
      wakeSettleParents(tx, settleMatches);
    }
  }

  /**
   * 普通终止的委派收敛判据：子执行没有尚未冻结结果的直接子 Join，没有待处理输入（QUEUED 消息/通知，或已物化但未越过输入水位的 APPLIED 通知）， 且经 {@link
   * ThreadContextClassifier} 判定的本地上下文已完全空闲（非续作、非待 apply、非活跃 Model/Tool，且非 owner 压缩）。
   *
   * <p>状态与结算共用同一事实判据，不把本地单轮 TURN_END 冒充为整段委派的完成。直接子 Join 自身也遵循同一判据，自底向上自然收敛。
   */
  static boolean isQuiescent(HarnessStore.Transaction tx, ThreadState child) {
    int incompleteChildJoins = tx.joins().countIncompleteChildren(child.id());
    boolean hasInputDemand = ThreadInputDemand.hasInputDemand(tx, child);
    EntryPath path = tx.entries().loadPath(child.headEntryId());
    boolean hasLiveContext = path.openTurnStart().isPresent();
    if (!hasLiveContext
        && path.headIgnoringTrailingControlEntries().payload() instanceof TurnEndPayload end
        && end.continueModel()) {
      for (Entry entry : path.entries()) {
        if (entry.id().equals(end.turnStartEntryId())
            && entry.payload() instanceof TurnStartPayload start) {
          hasLiveContext = child.id().equals(start.ownerThreadId());
          break;
        }
      }
    }
    boolean hasOpenCompaction =
        path.openTurnStart()
            .map(
                entry ->
                    entry.payload() instanceof TurnStartPayload start
                        && start.reason() == TurnStartReason.COMPACTION
                        && child.id().equals(start.ownerThreadId()))
            .orElse(false);
    boolean hasCompactionObligation =
        hasOpenCompaction || tx.joins().hasIncompleteOwnerChild(child.id());
    return ThreadActivityEvaluator.isQuiescent(
        child.executionControl(),
        hasLiveContext,
        hasCompactionObligation,
        hasInputDemand,
        incompleteChildJoins,
        ExecutionExitLedger.hasUnconfirmed(tx, child.id()));
  }

  /**
   * 对一批刚冻结的 NOTIFY_PARENT Join 执行父 Thread 交付：构造 NOTIFICATION 命令并预留父序列；父为 RUNNABLE 时请求 THREAD
   * wake，父为 STOPPED 时把通知直接固化到历史而不唤醒模型。
   */
  private static void deliverMatchedJoins(
      HarnessStore.Transaction tx, List<ThreadJoin> matched, Instant now) {
    Map<UUID, ThreadState> parents = new HashMap<>();
    Map<UUID, Long> nextSequence = new HashMap<>();
    Map<UUID, Integer> deliveryCounts = new HashMap<>();
    Map<UUID, List<ThreadJoinCompletion.Delivery>> deliveriesByParent = new HashMap<>();
    for (ThreadJoin join : matched) {
      UUID parentId = join.parentThreadId();
      ThreadState parent = parents.get(parentId);
      if (parent == null) {
        parent =
            tx.threads()
                .find(parentId)
                .orElseThrow(
                    () ->
                        new IllegalStateException(
                            "parent thread " + parentId + " not found while delivering join"));
        parents.put(parentId, parent);
        nextSequence.put(parentId, parent.nextCommandSequence());
      }
      long sequence = nextSequence.get(parentId);
      ThreadJoinCompletion.Delivery delivery =
          ThreadJoinCompletion.buildDelivery(tx, join, parent, sequence, now);
      deliveriesByParent.computeIfAbsent(parentId, ignored -> new ArrayList<>()).add(delivery);
      nextSequence.put(parentId, sequence + 1);
      deliveryCounts.merge(parentId, 1, Integer::sum);
    }
    if (deliveriesByParent.isEmpty()) {
      return;
    }
    List<ThreadCommand> commands = new ArrayList<>();
    for (List<ThreadJoinCompletion.Delivery> deliveries : deliveriesByParent.values()) {
      for (ThreadJoinCompletion.Delivery delivery : deliveries) {
        commands.add(delivery.command());
      }
    }
    tx.commands().insert(commands);
    for (List<ThreadJoinCompletion.Delivery> deliveries : deliveriesByParent.values()) {
      for (ThreadJoinCompletion.Delivery delivery : deliveries) {
        tx.joins().update(delivery.delivered());
      }
    }
    for (Map.Entry<UUID, List<ThreadJoinCompletion.Delivery>> entry :
        deliveriesByParent.entrySet()) {
      ThreadState parent = parents.get(entry.getKey());
      int count = deliveryCounts.get(entry.getKey());
      List<ThreadJoinCompletion.Delivery> deliveries = entry.getValue();
      if (parent.executionControl().isStopped()) {
        materializeNotifications(tx, parent, deliveries, count, now);
      } else {
        ThreadState advanced = parent.reserveCommandSequences(count, now);
        tx.threads().update(advanced);
        tx.work().request(new WorkTarget(WorkTargetType.THREAD, parent.id()));
      }
    }
  }

  /** 已停止父 Thread：把交付通知按序列顺序直接追加为历史 NOTIFICATION Entry 并标记命令已应用（不唤醒模型）。 */
  private static void materializeNotifications(
      HarnessStore.Transaction tx,
      ThreadState parent,
      List<ThreadJoinCompletion.Delivery> deliveries,
      int count,
      Instant now) {
    List<ThreadCommand> applied = new ArrayList<>(deliveries.size());
    UUID head = parent.headEntryId();
    for (ThreadJoinCompletion.Delivery delivery : deliveries) {
      NotificationCommandPayload payload =
          (NotificationCommandPayload) delivery.command().payload();
      UUID entryId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  entryId,
                  parent.sessionId(),
                  head,
                  new NotificationPayload(
                      payload.notificationId(),
                      payload.kind(),
                      payload.sourceThreadId(),
                      payload.message(),
                      payload.job()),
                  now));
      applied.add(delivery.command().markApplied(entryId));
      head = entryId;
    }
    tx.commands().update(applied);
    long watermark = parent.nextCommandSequence() + count - 1L;
    ThreadState advanced =
        parent.reserveCommandSequencesAdvanceHeadAndInput(count, head, watermark, now);
    tx.threads().update(advanced);
  }

  /**
   * 对一批刚冻结的结算型 Join 唤醒父侧交付 Work：Owner-turn 请求父 THREAD，task 请求 invocation 对应的 TOOL。结果只冻结 receipt，不构造
   * JOB_RESULT 通知、不分配父序列。STOPPED 父不恢复执行，仅当前维护压缩的匹配票据可以请求结算 Work。
   */
  private static void wakeSettleParents(
      HarnessStore.Transaction tx, List<ThreadJoin> settleMatches) {
    Set<UUID> parents = new LinkedHashSet<>();
    for (ThreadJoin join : settleMatches) {
      if (join.parentThreadId() != null) {
        parents.add(join.parentThreadId());
      }
    }
    Set<UUID> threadParents = new LinkedHashSet<>();
    for (ThreadJoin join : settleMatches) {
      if (join.delivery() == JoinDelivery.SETTLE_OWNER_TURN) {
        threadParents.add(join.parentThreadId());
      }
    }
    Set<UUID> stoppedParents = new LinkedHashSet<>();
    Set<WorkTarget> targets =
        new TreeSet<>(
            Comparator.comparingInt((WorkTarget target) -> target.type().rank())
                .thenComparing(target -> target.type().value())
                .thenComparing(WorkTarget::id, UuidOrder.COMPARATOR));
    for (UUID parentId : parents) {
      ThreadState parent = tx.threads().lock(parentId).orElseThrow();
      if (parent.executionControl().isStopped()) {
        if (threadParents.contains(parentId) && settlesOpenMaintenance(tx, parent, settleMatches)) {
          targets.add(new WorkTarget(WorkTargetType.THREAD, parentId));
        } else {
          tx.threads().update(parent.touchVersion(tx.now()));
        }
        stoppedParents.add(parentId);
      } else if (threadParents.contains(parentId)) {
        targets.add(new WorkTarget(WorkTargetType.THREAD, parentId));
      }
    }
    for (ThreadJoin join : settleMatches) {
      if (join.delivery() != JoinDelivery.SETTLE_TOOL_RESULT
          || stoppedParents.contains(join.parentThreadId())) {
        continue;
      }
      ToolInvocation tool = tx.tools().find(join.invocationId()).orElse(null);
      if (tool != null
          && (tool.status() == ToolInvocationStatus.RUNNING
              || tool.status() == ToolInvocationStatus.WAITING_CHILD)) {
        targets.add(new WorkTarget(WorkTargetType.TOOL, join.invocationId()));
      }
    }
    for (WorkTarget target : targets) {
      tx.work().request(target);
    }
  }

  private static boolean settlesOpenMaintenance(
      HarnessStore.Transaction tx, ThreadState parent, List<ThreadJoin> matches) {
    return CompactionTurns.openUserRequest(
            tx.entries().loadCurrent(parent.headEntryId()).openTurnStart(), parent.id())
        .filter(
            start ->
                matches.stream()
                    .anyMatch(
                        join ->
                            join.delivery() == JoinDelivery.SETTLE_OWNER_TURN
                                && parent.id().equals(join.parentThreadId())
                                && start.joinInvocationId().equals(join.invocationId())
                                && start.childThreadId().equals(join.childThreadId())))
        .isPresent();
  }

  /** 在已确定继续运行的边界把 max-turn 短预算提醒作为 NOTIFICATION 物化到历史（按 Join 幂等，不分配邮箱 sequence）。 */
  public ThreadState remindSoftBudgetIfDue(
      HarnessStore.Transaction tx, ThreadState thread, EntryPath path, Instant now) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(thread, "thread");
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(now, "now");

    List<ThreadJoin> joins = tx.joins().loadIncomplete(thread.id());
    if (joins.isEmpty()) {
      return thread;
    }
    ThreadState current = thread;
    EntryPath currentPath = path;
    for (ThreadJoin join : joins) {
      if (join.maxTurns() == null || join.maxTurns() <= 0 || join.reminderTurn() > 0) {
        continue;
      }
      int actualTurns = countActualTurns(tx, currentPath, join);
      if (actualTurns < join.maxTurns()) {
        continue;
      }
      UUID notificationId =
          UUID.nameUUIDFromBytes(
              (DEFAULT_MAX_TURNS_REMINDER_TAG + ":" + join.invocationId())
                  .getBytes(StandardCharsets.UTF_8));
      if (containsNotification(currentPath, notificationId)) {
        continue;
      }
      UUID entryId = tx.nextId();
      Entry entry =
          new Entry(
              entryId,
              current.sessionId(),
              currentPath.head().id(),
              new NotificationPayload(
                  notificationId,
                  NotificationKind.TASK_BUDGET,
                  join.childThreadId(),
                  new AgentMessage(
                      AgentMessageRole.USER,
                      List.of(new TextMessageContent(DEFAULT_MAX_TURNS_REMINDER_TEXT))),
                  null),
              now);
      tx.entries().insert(entry);
      current = current.advanceHead(entryId, now);
      tx.threads().update(current);
      List<Entry> extended = new ArrayList<>(currentPath.entries());
      extended.add(entry);
      currentPath = new EntryPath(extended);
      tx.joins().update(join.remind(actualTurns, now));
    }
    return current;
  }

  private static boolean containsNotification(EntryPath path, UUID notificationId) {
    for (Entry entry : path.entries()) {
      if (entry.payload() instanceof NotificationPayload notification
          && notification.notificationId().equals(notificationId)) {
        return true;
      }
    }
    return false;
  }

  /** 从 join 源命令的已应用 Entry 起计模型工作轮，忽略 COMPACTION / STOP。 */
  public static int countActualTurns(HarnessStore.Transaction tx, EntryPath path, ThreadJoin join) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(join, "join");

    ThreadCommand sourceCommand =
        tx.commands().find(join.childThreadId(), join.sourceCommandSequence()).orElse(null);
    if (sourceCommand == null || sourceCommand.appliedEntryId() == null) {
      return 0;
    }
    UUID appliedStart = sourceCommand.appliedEntryId();
    List<Entry> entries = path.entries();
    int startIndex = -1;
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(appliedStart)) {
        startIndex = i;
        break;
      }
    }
    if (startIndex < 0) {
      return 0;
    }
    int count = 0;
    for (int i = startIndex; i < entries.size(); i++) {
      if (entries.get(i).payload() instanceof TurnStartPayload turn
          && turn.reason() != TurnStartReason.COMPACTION
          && turn.reason() != TurnStartReason.STOP) {
        count++;
      }
    }
    return count;
  }
}
