package fun.fengwk.kkstudio.harness.runtime;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.ActiveExecution;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.interaction.EnvironmentToolWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.job.JobOperations;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobView;
import fun.fengwk.kkstudio.harness.api.join.RunningToolCall;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.harness.api.tool.ToolFileMutationOrder;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.driver.TurnDrivers;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment;
import fun.fengwk.kkstudio.harness.runtime.thread.ExecutionActivity;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Root Harness command/control/query 平面：durable Agent Runtime 的同步公共入口。
 *
 * <p>同步控制操作通过短事务与规范锁序 Session -&gt; Thread -&gt; Commands -&gt; Driver 私有行 -&gt; ToolInvocation
 * siblings -&gt; Work 保证 durable 状态一致；手动压缩在同一短事务内完成 version 校验、candidate 构造、同库 resolve
 * 与提交。业务拒绝区分可恢复冲突与未找到；被破坏的持久化不变量（所有权错误、sibling 混合挂接、callIndex 不连续）仍为 {@link
 * IllegalStateException}。所有持久化时间取自事务的 {@link HarnessStore.Transaction#now()}。
 *
 * <p>本类实现 {@link #submitTurn}、{@link #stopTurn}、{@link #submitTurnToolInput}、{@link
 * #decideTurnToolApproval}、{@link #setThreadYolo}、{@link #renameSession}、{@link
 * #manualCompactionAvailability}、{@link #compactThread}、{@link #getThreadSnapshot} 与 {@link
 * #listThreadsBySession}。
 *
 * <p>Thread 控制请求值类型位于 {@code harness.api.thread}。
 */
@Slf4j
public final class HarnessRuntime implements JobOperations {

  private static final Consumer<Long> NO_OP_CANCELLER = ignored -> {};

  private final HarnessStore store;
  private final DriverRegistry driverRegistry;
  private final StopControl stopControl;
  private final ToolInputControl toolInputControl;
  private final ManualCompactionControl manualCompactionControl;
  private final ThreadSnapshotReader snapshotReader;
  private final ThreadTreeProjector treeProjector;
  private final ThreadStatusReader statusReader;
  private final ExecutionExitAbandonment exitAbandonment;
  private final InteractionPages interactionPages;
  private final Consumer<Long> driverExecutionCanceller;
  private final Consumer<Long> toolExecutionCanceller;

  /** 创建仅含 control 面的 Runtime，不承载本地 Driver/Tool execution。 */
  public HarnessRuntime(
      HarnessStore store,
      DriverRegistry driverRegistry,
      CompactionConfigProvider compactionConfigProvider) {
    this(
        store,
        driverRegistry,
        compactionConfigProvider,
        NO_OP_CANCELLER,
        NO_OP_CANCELLER,
        NO_OP_CANCELLER);
  }

  /** 由具体 Driver/Processor wiring 与 local execution adapter 共用的构造方法。 */
  public HarnessRuntime(
      HarnessStore store,
      DriverRegistry driverRegistry,
      CompactionConfigProvider compactionConfigProvider,
      Consumer<Long> driverExecutionCanceller,
      Consumer<Long> toolExecutionCanceller,
      Consumer<Long> shellExecutionCanceller) {
    Objects.requireNonNull(shellExecutionCanceller, "shellExecutionCanceller");
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
    this.snapshotReader = new ThreadSnapshotReader(driverRegistry);
    this.statusReader = new ThreadStatusReader(driverRegistry);
    this.treeProjector = new ThreadTreeProjector(store, statusReader);
    this.exitAbandonment = new ExecutionExitAbandonment(store, () -> driverRegistry);
    this.interactionPages = new InteractionPages(store);
    this.stopControl =
        new StopControl(
            store,
            driverRegistry,
            id -> cancelLocalExecution(shellExecutionCanceller, "Shell", id));
    this.toolInputControl = new ToolInputControl(this.store, driverRegistry);
    this.manualCompactionControl =
        new ManualCompactionControl(
            this.store,
            driverRegistry,
            Objects.requireNonNull(compactionConfigProvider, "compactionConfigProvider"));
    this.driverExecutionCanceller =
        Objects.requireNonNull(driverExecutionCanceller, "driverExecutionCanceller");
    this.toolExecutionCanceller =
        Objects.requireNonNull(toolExecutionCanceller, "toolExecutionCanceller");
  }

  /** Accepts explicit authorized input against an execution root. */
  public TurnReceipt submitTurn(TurnCommand command, AcceptancePreflight preflight) {
    return store.transaction(tx -> TurnAdmission.submit(tx, command, preflight, driverRegistry));
  }

  public Optional<TurnIdentity> findActiveTurn(Long rootThreadId) {
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(rootThreadId)
                .filter(thread -> thread.id().equals(thread.rootThreadId()))
                .flatMap(
                    thread ->
                        Optional.ofNullable(
                            ExecutionActivity.read(tx, thread, driverRegistry).identity())));
  }

  /** Checks the exact target after the caller has taken its execution tree lock. */
  public void requireActiveTurnInAdmission(Long threadId, TurnIdentity expected) {
    store.transaction(
        tx -> {
          ThreadState thread = snapshotThread(tx, threadId);
          var current =
              TurnAdmission.requireActor(
                  tx, thread, expected.controlId(), expected.actorId(), driverRegistry);
          if (!expected.equals(current)) {
            throw DomainException.conflict(
                HarnessConflictReason.TURN_TARGET_INACTIVE.name(), "turn target changed");
          }
          return null;
        });
  }

  /** Reads the active identity of the exact tool-owning Thread, including delegated children. */
  public Optional<TurnIdentity> findActiveThreadTurn(Long threadId) {
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(threadId)
                .flatMap(
                    thread ->
                        Optional.ofNullable(
                            ExecutionActivity.read(tx, thread, driverRegistry).identity())));
  }

  /** 为授权预读精确 Thread 的回合身份；仅重放时查找当前分支上由该 Thread 发起的回合。 */
  public TurnIdentity requireThreadTurnIdentity(Long threadId, Long controlId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(controlId, "controlId");
    return store.readSnapshot(
        tx -> {
          ThreadState thread =
              tx.threads()
                  .find(threadId)
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + threadId + " does not exist"));
          TurnIdentity active = findActiveThreadTurn(tx, thread).orElse(null);
          if (active != null && controlId.equals(active.controlId())) {
            return active;
          }
          var pathEntries = tx.entries().loadPath(thread.headEntryId()).entries();
          for (var entry : pathEntries) {
            if (entry.payload() instanceof IdentityPayload start
                && threadId.equals(start.ownerThreadId())
                && start.identity() != null
                && controlId.equals(start.identity().controlId())) {
              return start.identity();
            }
          }
          // 首轮前的纯控制 Stop 不产生 TURN_START：由 root 回执精确目标对定位该次 Stop，再从对应取消输入还原冻结身份用于授权锁。
          var pathIds = pathEntries.stream().map(Entry::id).collect(Collectors.toSet());
          for (var receipt : tx.stops().loadByThread(threadId)) {
            if (receipt.actorId() == null
                || !controlId.equals(receipt.controlId())
                || receipt.stopBoundaryEntryId() == null
                || !pathIds.contains(receipt.stopBoundaryEntryId())) {
              continue;
            }
            for (var cancelled :
                tx.commands().loadCancelledByRequest(threadId, receipt.stopRequestId())) {
              TurnIdentity identity = CommandTurns.identity(tx, cancelled);
              if (identity != null && controlId.equals(identity.controlId())) {
                return identity;
              }
            }
          }
          throw DomainException.conflict(
              HarnessConflictReason.TURN_TARGET_INACTIVE.name(),
              "turn is not active or available for replay");
        });
  }

  /** 在调用方持有的事务内读取精确 Thread 的活动身份，不另开快照事务。 */
  public Optional<TurnIdentity> findActiveThreadTurn(
      HarnessStore.Transaction tx, ThreadState thread) {
    return Optional.ofNullable(ExecutionActivity.read(tx, thread, driverRegistry).identity());
  }

  /**
   * Reads the open turn settings or current branch settings without opening a snapshot transaction.
   */
  public Optional<BranchSettings> findCurrentSettings(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(
        tx ->
            tx.threads()
                .find(threadId)
                .map(
                    thread -> {
                      EntryPath path = tx.entries().loadPath(thread.headEntryId());
                      return path.openTurnStart()
                          .filter(entry -> entry.payload() instanceof TurnStartPayload)
                          .map(entry -> ((TurnStartPayload) entry.payload()).settings())
                          .orElseGet(path::baseSettings);
                    }));
  }

  /** Reads the same effective branch settings as a Thread snapshot, without its Job projection. */
  public Optional<BranchSettings> findBranchSettings(Long threadId) {
    return store.transaction(
        tx ->
            tx.threads()
                .find(threadId)
                .map(thread -> tx.entries().loadBranchSettings(thread.headEntryId())));
  }

  /** Pre-reads frozen authorization for an accepted append even after the target turn has ended. */
  public Optional<TurnIdentity> findAcceptedAppendAuthorization(TurnCommand.Append append) {
    return store.readSnapshot(tx -> TurnAdmission.acceptedAppendAuthorization(tx, append));
  }

  /**
   * Rejects a reused append idempotency key for different content or actor before model resolution.
   */
  public void rejectAppendKeyReuse(TurnCommand.Append append) {
    store.readSnapshot(
        tx -> {
          TurnAdmission.rejectAppendKeyReuse(tx, append);
          return null;
        });
  }

  /** 整棵执行树无活动义务，且邮箱中没有排队命令，才允许定时输入。 */
  public boolean isTreeConverged(Long rootThreadId) {
    return store.transaction(
        tx -> {
          var target =
              tx.threads().find(rootThreadId).orElseThrow(() -> DomainException.notFound("thread"));
          return tx.threads().listByRoot(target.rootThreadId()).stream()
              .allMatch(
                  thread ->
                      ExecutionActivity.read(tx, thread, driverRegistry).converged()
                          && tx.commands().listQueued(thread.id()).isEmpty());
        });
  }

  /** Resolves one registered live host command source before product authorization. */
  public Optional<ActiveExecution> findActiveExecution(Long executionId) {
    return store.readSnapshot(tx -> findActiveExecution(tx, executionId));
  }

  /** Rechecks an execution in the caller's transaction, including after locking its Thread. */
  public Optional<ActiveExecution> findActiveExecution(
      HarnessStore.Transaction tx, Long executionId) {
    return ActiveExecutionQuery.find(tx, executionId, driverRegistry);
  }

  /** Rechecks a command source in the caller's admission transaction holding its tree lock. */
  public Optional<ActiveExecution> findActiveExecutionInAdmission(Long executionId) {
    return store.transaction(tx -> ActiveExecutionQuery.find(tx, executionId, driverRegistry));
  }

  /** 只读重放已接受的子代理委派：按 invocationId 的 Join 或续用 Thread 上的命令回放，不要求父执行仍活动。 */
  public Optional<SubagentTaskReceipt> findSubagentTask(SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    return store.readSnapshot(tx -> SubagentTasks.replay(tx, request));
  }

  /** 树锁内先重放；续用子 Thread 上有本父运行中的任务时追加并返回回执，否则返回空。 */
  public Optional<SubagentTaskReceipt> appendSubagentTask(SubagentTaskRequest request) {
    Objects.requireNonNull(request, "request");
    if (request.resumeThreadId() == null) {
      return Optional.empty();
    }
    return store.transaction(
        tx -> {
          Map<Long, ThreadState> locked =
              ThreadTreeLocking.lockTreeAndAncestors(tx, request.resumeThreadId());
          return SubagentTasks.append(tx, request, locked, driverRegistry);
        });
  }

  /** 子代理委派唯一准入路径：先取全局 Join 准入锁再取树锁，锁内依次重放、追加、开始新任务。 */
  public SubagentTaskReceipt startSubagentTask(SubagentTaskStart start) {
    Objects.requireNonNull(start, "start");
    return store.transaction(
        tx -> {
          tx.joins().lockAdmission();
          Long anchor =
              start.request().resumeThreadId() != null
                  ? start.request().resumeThreadId()
                  : start.request().parentThreadId();
          Map<Long, ThreadState> locked = ThreadTreeLocking.lockTreeAndAncestors(tx, anchor);
          return SubagentTasks.start(tx, start, locked, driverRegistry);
        });
  }

  /** 窄查询仍在 RUNNING 且所属 Thread 未停止的工具调用所属 Thread 与冻结身份。 */
  public Optional<RunningToolCall> findRunningToolCall(Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.readSnapshot(tx -> tx.tools().findRunningToolCall(invocationId));
  }

  /** 窄查询本父的 SUBAGENT 当前分支设置里的 Agent ID；不满足归属或 kind 时返回空。 */
  public Optional<Long> findSubagentBranchAgentId(Long threadId, Long parentThreadId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(parentThreadId, "parentThreadId");
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(threadId)
                .filter(
                    thread ->
                        thread.kind() == ThreadKind.SUBAGENT
                            && Objects.equals(thread.parentThreadId(), parentThreadId))
                .map(thread -> tx.entries().loadBranchSettings(thread.headEntryId()).agentId()));
  }

  /**
   * Creates the Session and its execution root in the caller's transaction. The placement hook
   * inserts the already-authorized product row after the Session FK exists, before first input
   * preflight. Neither hook runs on replay. No head CAS is needed for the new root.
   */
  public Optional<TurnReceipt> createSession(
      Long sessionId,
      Long threadId,
      String sessionName,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<Long> insertPlacement,
      AcceptancePreflight preflight) {
    return store.transaction(
        tx ->
            NewExecutionRoots.createSession(
                tx,
                sessionId,
                threadId,
                sessionName,
                initialSettings,
                firstTurn,
                insertPlacement,
                preflight,
                driverRegistry));
  }

  /**
   * Creates a new idle session from the source turn's visible history. The placement hook runs only
   * for a new session, after its row exists and before copied entries are retained.
   */
  public ThreadState createForkedSession(
      Long sessionId,
      Long threadId,
      String sessionName,
      Long sourceThreadId,
      Long turnEndEntryId,
      Consumer<Long> insertPlacement,
      BiConsumer<Long, List<Entry>> retainCopied) {
    Objects.requireNonNull(insertPlacement, "insertPlacement");
    Objects.requireNonNull(retainCopied, "retainCopied");
    return store.transaction(
        tx ->
            NewExecutionRoots.createForkedSession(
                tx,
                sessionId,
                threadId,
                sessionName,
                sourceThreadId,
                turnEndEntryId,
                insertPlacement,
                retainCopied,
                driverRegistry));
  }

  /** Creates a same-session execution root at the specified cut and accepts its first turn. */
  public TurnReceipt createExecutionBranch(
      Long sourceThreadId,
      Long expectedHeadEntryId,
      Long turnEndEntryId,
      Long threadId,
      String threadName,
      OpeningTurn firstTurn,
      AcceptancePreflight preflight) {
    return createExecutionBranch(
        sourceThreadId,
        expectedHeadEntryId,
        turnEndEntryId,
        threadId,
        threadName,
        firstTurn,
        preflight,
        null);
  }

  /** Uses the product's complete branch intent digest as the durable creation identity. */
  public TurnReceipt createExecutionBranch(
      Long sourceThreadId,
      Long expectedHeadEntryId,
      Long turnEndEntryId,
      Long threadId,
      String threadName,
      OpeningTurn firstTurn,
      AcceptancePreflight preflight,
      String creationRequestHash) {
    return store.transaction(
        tx ->
            NewExecutionRoots.createBranch(
                tx,
                sourceThreadId,
                expectedHeadEntryId,
                turnEndEntryId,
                threadId,
                threadName,
                firstTurn,
                preflight,
                driverRegistry,
                creationRequestHash));
  }

  /** Finds an already accepted command's immutable receipt without creating or advancing work. */
  public Optional<TurnReceipt> findTurnReceipt(Long threadId, UUID idempotencyKey) {
    return findTurnReceipt(threadId, CommandKeyKind.EXTERNAL, idempotencyKey);
  }

  public Optional<TurnReceipt> findTurnReceipt(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    Objects.requireNonNull(keyKind, "keyKind");
    return store.transaction(
        tx -> {
          var command =
              tx.commands().findByIdempotencyKey(threadId, keyKind, idempotencyKey).orElse(null);
          var thread = tx.threads().find(threadId).orElse(null);
          return command == null || thread == null
              ? Optional.empty()
              : Optional.of(TurnAdmission.receipt(tx, thread, command));
        });
  }

  /** Checks the immutable Entry cut without requiring a history-wide read snapshot. */
  public boolean isTurnEndOnPath(Long threadId, Long cutId) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(cutId, "cutId");
    return store.transaction(
        tx -> {
          var thread = tx.threads().find(threadId).orElse(null);
          if (thread == null) {
            return false;
          }
          var cut =
              tx.entries()
                  .find(cutId)
                  .filter(
                      entry ->
                          entry.sessionId().equals(thread.sessionId())
                              && entry.payload() instanceof TurnEndPayload);
          return cut.isPresent() && tx.entries().isAncestor(thread.headEntryId(), cut.get().id());
        });
  }

  /** Thread 的不可变执行根；Thread 不存在时为空。 */
  public Optional<Long> findRootThreadId(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId).map(ThreadState::rootThreadId));
  }

  /** 查询 Thread 的不可变 Session 归属；Thread 不存在时为空。 */
  public Optional<Long> findThreadSessionId(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId).map(ThreadState::sessionId));
  }

  /** 查询 Thread 的当前 durable state；Thread 不存在时为空。 */
  public Optional<ThreadState> findThreadState(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId));
  }

  /**
   * 深删 Session 闭包。调用方须持有产品 owner 锁，并确保回调和本操作加入同一物理事务。 两个回调各执行一次，分别在 Thread 删除前和全部 Entry/Session
   * 删除前，接收不可变的现存 Session ID 列表。 任一失败均向调用方传播并回滚事务；空输入不打开事务或调用回调。
   */
  public void deleteSessions(
      List<Long> sessionIds,
      Consumer<List<Long>> deleteRelations,
      Consumer<List<Long>> releaseRefs) {
    List<Long> ids = List.copyOf(sessionIds);
    Objects.requireNonNull(deleteRelations, "deleteRelations");
    Objects.requireNonNull(releaseRefs, "releaseRefs");
    if (ids.isEmpty()) {
      return;
    }
    store.transaction(
        tx -> {
          SessionDeletion.delete(
              tx, ids, deleteRelations, releaseRefs, driverRegistry, driverRegistry);
          return null;
        });
  }

  public record DeletionThread(Long id, Long sessionId, Long rootId, Long headId) {}

  public record DeletionScope(List<Long> sessions, List<DeletionThread> threads) {}

  /** 锁内确认的目标及实际删除范围；保留的 Session 不进入引用释放列表。 */
  public record BranchDeletionScope(
      Long sessionId,
      Long threadId,
      String sessionName,
      String branchName,
      List<Long> deletedSessionIds,
      List<Long> deletedThreadIds) {
    public boolean lastBranch() {
      return deletedSessionIds.contains(sessionId);
    }
  }

  /** 调用方先锁产品放置；回调在执行树、Session 和目标 Thread 锁内执行。 */
  public void deleteBranch(
      Long sessionId,
      Long threadId,
      Consumer<BranchDeletionScope> beforeDelete,
      Consumer<List<Long>> releaseRefs) {
    Objects.requireNonNull(beforeDelete, "beforeDelete");
    Objects.requireNonNull(releaseRefs, "releaseRefs");
    store.transaction(
        tx -> {
          SessionDeletion.deleteBranch(
              tx, sessionId, threadId, beforeDelete, releaseRefs, driverRegistry);
          return null;
        });
  }

  /** The product holds its placement locks. The callback runs under execution tree locks. */
  public <T> T withSettledSessionDeletionScope(Long sessionId, Function<DeletionScope, T> inspect) {
    return store.transaction(
        tx -> {
          var locked = SessionDeletion.lockSettledScope(tx, List.of(sessionId), driverRegistry);
          return inspect.apply(deletionScope(tx, locked));
        });
  }

  /** Checks the exact current deletion closure before invoking either deletion callback. */
  public void deleteSession(
      Long sessionId,
      Consumer<DeletionScope> confirm,
      Consumer<List<Long>> removePlacement,
      Consumer<List<Long>> releaseRefs) {
    store.transaction(
        tx -> {
          var locked = SessionDeletion.lockSettledScope(tx, List.of(sessionId), driverRegistry);
          confirm.accept(deletionScope(tx, locked));
          SessionDeletion.checkAndDelete(tx, locked, removePlacement, releaseRefs, driverRegistry);
          return null;
        });
  }

  private static DeletionScope deletionScope(
      HarnessStore.Transaction tx, SessionDeletion.LockedScope scope) {
    return new DeletionScope(
        scope.sessions(),
        scope.threads().stream()
            .map(id -> tx.threads().find(id).orElseThrow())
            .map(t -> new DeletionThread(t.id(), t.sessionId(), t.rootThreadId(), t.headEntryId()))
            .toList());
  }

  /** 用同一个不取领域锁的只读快照，读取目标 Thread 所属执行树的窄摘要。 */
  public List<ThreadTreeNode> getThreadTree(Long threadId) {
    return treeProjector.project(threadId);
  }

  /** Reads the named Threads in order and in one read snapshot, without locks or history slices. */
  public List<ThreadStatus> getThreadStatuses(Collection<Long> threadIds) {
    List<Long> ids = List.copyOf(threadIds);
    if (ids.isEmpty()) {
      return List.of();
    }
    return store.readSnapshot(
        tx -> {
          List<ThreadStatus> statuses = new ArrayList<>(ids.size());
          for (Long id : ids) {
            ThreadState thread =
                tx.threads()
                    .find(id)
                    .orElseThrow(
                        () ->
                            DomainException.notFound("thread", "thread " + id + " does not exist"));
            var current = statusReader.read(tx, thread);
            statuses.add(
                new ThreadStatus(
                    thread, current.activity().status(), current.activity().identity()));
          }
          return List.copyOf(statuses);
        });
  }

  /** Batch admission check that joins the caller's write transaction. */
  public Set<Long> busyControlIds(Collection<Long> threadIds) {
    return store.transaction(
        tx -> ExecutionActivity.busyControls(tx, tx.threads().findAll(threadIds), driverRegistry));
  }

  /**
   * 在单个短 transaction 内重命名 Session：先 FOR UPDATE 锁 Session 行，name 规范化为非空单行后与当前值比较，同名即按原样返回 （网络重试
   * no-op）；否则仅替换显示名称，id / createdAt 不可变。本操作不触碰任何 Thread / Command / Entry / Work， 并发重命名为
   * last-commit-wins。
   */
  public Session renameSession(RenameSessionCommand command) {
    Objects.requireNonNull(command, "command");
    return store.transaction(
        tx -> {
          Session session =
              tx.sessions()
                  .lockForUpdate(command.sessionId())
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "session", "session " + command.sessionId() + " does not exist"));
          if (session.name().equals(command.name())) {
            return session;
          }
          Session updated = session.rename(command.name());
          tx.sessions().update(updated);
          return updated;
        });
  }

  /**
   * Updates the root YOLO switch while it is idle and records the enabling actor.
   *
   * <p>The caller performs the same authorization as turn start. The row lock serializes the busy
   * check with turn admission; active or queued work conflicts. Only the root row is changed, and
   * an unchanged value remains a no-op without touching its version or scheduling work.
   */
  public ThreadState setThreadYolo(Long threadId, Long actorId, boolean enabled) {
    return setThreadYolo(threadId, actorId, enabled, null);
  }

  public ThreadState setThreadYolo(
      Long threadId, Long actorId, boolean enabled, Long expectedVersion) {
    return updateThreadYolo(
        new SetThreadYoloCommand(threadId, enabled),
        null,
        Objects.requireNonNull(actorId, "actorId"),
        expectedVersion);
  }

  /** Sets the root switch only while the caller owns the specified accepted turn. */
  public ThreadState setTurnYolo(Long threadId, Long controlId, Long actorId, boolean enabled) {
    return setTurnYolo(threadId, controlId, actorId, enabled, null);
  }

  public ThreadState setTurnYolo(
      Long threadId, Long controlId, Long actorId, boolean enabled, Long expectedVersion) {
    return updateThreadYolo(
        new SetThreadYoloCommand(threadId, enabled),
        Objects.requireNonNull(controlId, "controlId"),
        Objects.requireNonNull(actorId, "actorId"),
        expectedVersion);
  }

  private ThreadState updateThreadYolo(
      SetThreadYoloCommand command, Long controlId, Long actorId, Long expectedVersion) {
    Objects.requireNonNull(command, "command");
    return store.transaction(
        tx -> {
          if (controlId != null) {
            ThreadTreeLocking.lockTreeAndAncestors(tx, command.threadId());
          }
          ThreadState thread =
              tx.threads()
                  .lock(command.threadId())
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + command.threadId() + " does not exist"));
          if (thread.parentThreadId() != null) {
            throw DomainException.validation(
                "thread",
                "thread "
                    + command.threadId()
                    + " follows its execution root and does not own a yolo switch");
          }
          if (controlId != null) {
            TurnAdmission.requireActor(tx, thread, controlId, actorId, driverRegistry);
          } else {
            if (!ExecutionActivity.read(tx, thread, driverRegistry).converged()) {
              throw DomainException.conflict(
                  HarnessConflictReason.TURN_BUSY.name(), "execution root is busy");
            }
          }
          if (expectedVersion != null && thread.version() != expectedVersion) {
            throw DomainException.conflict(
                HarnessConflictReason.STALE_VERSION.name(), "thread version no longer matches");
          }
          if (thread.yoloEnabled() == command.enabled()) {
            return thread;
          }
          ThreadState updated = thread.setRootYolo(command.enabled() ? actorId : null, tx.now());
          tx.threads().update(updated);
          return updated;
        });
  }

  /** Discovers the prior Agent to authorize; the caller must still validate the target head. */
  public Optional<Long> getManualCompactionAgentId(Long threadId) {
    return ManualCompactionControl.priorAgent(getThreadHistory(threadId).path(), threadId);
  }

  /** Checks the submitted head and Agent anchor without probing driver capabilities. */
  public void checkManualCompactionStart(
      Long threadId, Long expectedHead, TurnIdentity.AgentRef agent) {
    manualCompactionControl.checkStart(threadId, expectedHead, agent);
  }

  /** Advisory for this authorized intent; submission plans again under the execution locks. */
  public ManualCompactionAvailability manualCompactionAvailability(CompactThreadCommand command) {
    return manualCompactionControl.availability(command);
  }

  /** Accepts a manual compaction and installs its work in one transaction. */
  public CompactThreadResult compactThread(CompactThreadCommand command) {
    return manualCompactionControl.compactThread(command);
  }

  public List<JobView> listOwnJobs(Long threadId) {
    return store.readSnapshot(
        tx -> {
          ThreadState thread = tx.threads().find(threadId).orElseThrow();
          return LiveJobs.read(
                  tx, thread, ExecutionActivity.read(tx, thread, driverRegistry), driverRegistry)
              .stream()
              .filter(job -> job.source() == JobSource.KK)
              .toList();
        });
  }

  public String cancelOwnJob(Long threadId, String jobId) {
    return stopControl.cancelOwnJob(
        threadId, DecimalLongs.parsePositive(jobId, "jobId"), this::cancelStoppedExecutions);
  }

  /** Cancels a cloud or native Job without stopping its owner or siblings. */
  public void cancelJob(
      Long threadId, JobSource source, String jobId, Long actorId, Long controlId) {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(actorId, "actorId");
    Objects.requireNonNull(controlId, "controlId");
    if (jobId == null || jobId.isBlank() || jobId.getBytes(StandardCharsets.UTF_8).length > 256) {
      throw DomainException.validation("jobId", "jobId must contain 1 to 256 UTF-8 bytes");
    }
    Long invocationId = null;
    if (source == JobSource.KK) {
      try {
        invocationId = DecimalLongs.parsePositive(jobId, "jobId");
      } catch (IllegalArgumentException invalid) {
        throw DomainException.validation(
            "jobId", "KK jobId must be a canonical positive decimal string");
      }
    }
    stopControl.cancelJob(
        threadId, source, jobId, invocationId, actorId, controlId, this::cancelStoppedExecutions);
  }

  /** Stops an execution root at its locked version; a missing root is a no-op. */
  public void stopRoot(Long rootThreadId) {
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    stopControl.stopRoot(rootThreadId, this::cancelStoppedExecutions);
  }

  /**
   * System-only revocation entry point. Selectors run under Harness tree and thread locks. They may
   * read committed qualification state in the same database without taking product locks, but must
   * not perform external I/O. Also marks generations with a revoked dependency that does not
   * invalidate the whole turn.
   */
  public void stopRevokedTurns(
      Collection<Long> rootThreadIds,
      Predicate<TurnIdentity> revoked,
      BiPredicate<TurnIdentity, ExecutionExitFact> revokedExecution) {
    if (!rootThreadIds.isEmpty()) {
      stopControl.stopRevokedTurns(
          rootThreadIds, revoked, revokedExecution, this::cancelStoppedExecutions);
    }
  }

  /** Stops only the specified actor-owned turn; its stopRequestId replay is turn-checked. */
  public StopResult stopTurn(TurnStopCommand command) {
    Objects.requireNonNull(command, "command");
    StopControl.Commit commit = stopControl.stop(command, this::cancelStoppedExecutions);
    return commit.result();
  }

  /**
   * 用户显式放弃等待一个具体执行代次的退出确认。放弃是独立事实，不冒充物理退出，也不取消任何执行。
   *
   * <p>只接受已 STOPPED 的 Thread；锁序为执行树 -&gt; Session -&gt; Thread。首次放弃要求 expectedVersion
   * 精确匹配，并在同一事务内推进 Thread version 与已收敛的 Join 结算。重复放弃或已被真实证据确认的同一事实是安全 replay，不因旧 expectedVersion
   * 失败；执行不属于目标 Thread、Thread 仍 RUNNABLE 或版本过期均拒绝。Thread 深删后不存在可放弃事实。
   */
  public void abandonExecution(
      Long threadId,
      Long executionId,
      Long actorId,
      ExecutionExitAbandonment.Target authorized,
      long expectedVersion) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(executionId, "executionId");
    if (expectedVersion < 0) {
      throw DomainException.validation("expectedVersion", "expectedVersion must not be negative");
    }
    exitAbandonment.abandon(
        threadId,
        executionId,
        Objects.requireNonNull(actorId, "actorId"),
        authorized,
        expectedVersion);
  }

  /** Pre-read before taking product locks; the mutation rechecks the same bound turn. */
  public Optional<ExecutionExitAbandonment.Target> findExecutionAbandonmentTarget(
      Long threadId, Long executionId) {
    return exitAbandonment.findTarget(threadId, executionId);
  }

  /** Answers the invocation identified by questionId only while its actor-owned turn is active. */
  public ToolInputAcceptance submitTurnToolInput(TurnToolInputSubmissionCommand command) {
    return toolInputControl.submit(command);
  }

  /**
   * Count unfinished edit/write siblings after the requested invocation that target the same file.
   * This read-only query does not lock the Thread or load its Entry history.
   */
  public int countQueuedSameFileMutationsAfter(Long invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.transaction(
        tx -> {
          ToolInvocation current = tx.tools().find(invocationId).orElse(null);
          if (current == null) {
            return 0;
          }
          var key = ToolFileMutationOrder.key(current);
          if (key.isEmpty()) {
            return 0;
          }
          int count = 0;
          for (ToolInvocation candidate :
              tx.tools().loadByAssistantEntry(current.assistantEntryId())) {
            if (candidate.callIndex() > current.callIndex()
                && !candidate.status().isTerminal()
                && ToolFileMutationOrder.key(candidate).filter(key.get()::equals).isPresent()) {
              count++;
            }
          }
          return count;
        });
  }

  /**
   * 读取一页待处理 Interaction（{@code WAITING_INPUT} / {@code WAITING_APPROVAL}），按 {@code (createdAt, id)}
   * 稳定升序的 keyset 游标分页。
   */
  public PendingInteractionPage listPendingInteractions(
      Instant afterCreatedAt, Long afterId, int limit) {
    return interactionPages.pendingInteractions(afterCreatedAt, afterId, limit);
  }

  /** 读取冻结环境的待领取调用候选，按根 + 环境聚合后按代表键分页。 */
  public PendingEnvironmentWaitPage listEnvironmentWaitCandidates(
      Instant afterRepresentativeCreatedAt, Long afterRepresentativeInvocationId, int limit) {
    return interactionPages.environmentWaitCandidates(
        afterRepresentativeCreatedAt, afterRepresentativeInvocationId, limit);
  }

  /**
   * 读取一批调用的冻结环境、READY 状态和 Work 可领取性及时间边界，不判断环境在线状态。
   *
   * <p>它与 {@link #listEnvironmentWaitCandidates} 读同一 Work 事实、同一权威时间域，不做根+环境聚合。
   */
  public List<EnvironmentToolWait> listEnvironmentToolWaits(Collection<Long> invocationIds) {
    Objects.requireNonNull(invocationIds, "invocationIds");
    if (invocationIds.isEmpty()) {
      return List.of();
    }
    List<Long> ids = List.copyOf(invocationIds);
    return store.transaction(tx -> List.copyOf(tx.tools().listEnvironmentWaits(ids)));
  }

  /** Decides the specified invocation's approval only while its actor-owned turn is active. */
  public ToolInvocation decideTurnToolApproval(TurnToolApprovalCommand command) {
    return toolInputControl.decideApproval(command);
  }

  /**
   * 读取 Thread 当前 durable state 与完整 EntryPath，不读取运行时投影，也不获取锁。
   *
   * <p>Thread 不存在时按领域 NOT_FOUND 拒绝。
   */
  public ThreadHistory getThreadHistory(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.readSnapshot(
        tx -> {
          ThreadState thread =
              tx.threads()
                  .find(threadId)
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + threadId + " does not exist"));
          return new ThreadHistory(thread, tx.entries().loadPath(thread.headEntryId()));
        });
  }

  /**
   * 在单个短 transaction 内读取一次完整的 Thread snapshot（Thread -&gt; queued Commands -&gt; applicable Driver
   * 状态 -&gt; Tool siblings），跨 transaction 永不混合状态。
   *
   * <p>只读一致性快照允许返回并发提交前的完整旧态。checkpoint 可以独立推进，不能以 Thread version 缓存快照。
   */
  public ThreadSnapshot getThreadSnapshot(Long threadId) {
    return getThreadSnapshot(threadId, null);
  }

  /**
   * 在一个事务中读取同一 Thread 的多份快照；每份按对应位置的游标裁剪 Entry，其他状态共用同一读取投影。
   *
   * <p>结果与 {@code afterEntryIds} 等长且顺序一致。元素为 null 时返回完整历史；head 游标返回空增量并保留当前状态；未知或非祖先游标回退为完整历史。
   * 空游标列表返回空列表。
   */
  public List<ThreadSnapshot> getThreadSnapshots(Long threadId, List<Long> afterEntryIds) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(afterEntryIds, "afterEntryIds");
    List<Long> cursors = new ArrayList<>(afterEntryIds);
    if (cursors.isEmpty()) {
      return List.of();
    }
    return store.readSnapshot(
        tx -> snapshotReader.readAll(tx, snapshotThread(tx, threadId), cursors));
  }

  /** 返回指定游标后的历史，null 或非祖先游标返回完整历史。 */
  public ThreadSnapshot getThreadSnapshot(Long threadId, Long afterEntryId) {
    return getThreadSnapshots(threadId, Collections.singletonList(afterEntryId)).getFirst();
  }

  /** 追帧是准入操作：在可见性锁之后锁定 Thread，按自有 open Turn 和当前 head 核对尝试。 */
  public Optional<GenerationAttempt> generationAttempt(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(
        tx -> {
          var thread =
              tx.threads()
                  .lock(threadId)
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + threadId + " does not exist"));
          var state = tx.entries().loadCurrent(thread.headEntryId());
          var open = state.openTurnStartEntry();
          if (open == null) {
            return Optional.empty();
          }
          var driver = TurnDrivers.driver(state, threadId, driverRegistry);
          return driver == null
              ? Optional.empty()
              : driver.generationAttempt(
                  DriverCommits.storageOf(tx, driver.id()), thread, open.id());
        });
  }

  /** 控制命令回读：仅投影当前状态，不返回历史。 */
  public ThreadSnapshot getCurrentThreadSnapshot(Long threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.readSnapshot(
        tx -> {
          var thread = snapshotThread(tx, threadId);
          return snapshotReader.readAll(tx, thread, List.of(thread.headEntryId())).getFirst();
        });
  }

  private static ThreadState snapshotThread(HarnessStore.Transaction tx, Long threadId) {
    return tx.threads()
        .find(threadId)
        .orElseThrow(
            () -> DomainException.notFound("thread", "thread " + threadId + " does not exist"));
  }

  /** Reads an immutable prefix, rejecting an Entry from a different Session before loading it. */
  public EntryPath getSessionEntryPath(Long sessionId, Long entryId) {
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(entryId, "entryId");
    return store.transaction(
        tx -> {
          if (tx.entries()
              .find(entryId)
              .filter(entry -> entry.sessionId().equals(sessionId))
              .isEmpty()) {
            throw DomainException.notFound("entry", "entry does not exist in the session");
          }
          return tx.entries().loadPath(entryId);
        });
  }

  /** 读取 Session 的全部 Thread（当前 projection），按确定性 id 序；Session 不存在抛 NotFound。 */
  public List<ThreadState> listThreadsBySession(Long sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    return store.transaction(
        tx -> {
          if (tx.sessions().find(sessionId).isEmpty()) {
            throw DomainException.notFound("session", "session " + sessionId + " does not exist");
          }
          return tx.threads().listUserBySession(sessionId);
        });
  }

  /** 逐个 best-effort 取消本地执行；单个取消失败只记录日志，绝不中断其余取消，也不改变已 commit 的 Stop 结果。 */
  private void cancelStoppedExecutions(StopControl.Commit stopped) {
    cancelLocalExecutions(driverExecutionCanceller, "Driver", stopped.driverExecutionIds());
    cancelLocalExecutions(toolExecutionCanceller, "Tool", stopped.toolExecutionIds());
  }

  private static void cancelLocalExecutions(
      Consumer<Long> canceller, String executionType, List<Long> invocationIds) {
    for (Long invocationId : invocationIds) {
      cancelLocalExecution(canceller, executionType, invocationId);
    }
  }

  private static void cancelLocalExecution(
      Consumer<Long> canceller, String executionType, Long invocationId) {
    try {
      canceller.accept(invocationId);
    } catch (RuntimeException error) {
      log.warn(
          "failed to cancel local {} execution {} after durable stop",
          executionType,
          invocationId,
          error);
    }
  }
}
