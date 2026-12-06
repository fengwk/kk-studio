package fun.fengwk.kkstudio.harness.runtime;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.ActiveToolExecution;
import fun.fengwk.kkstudio.harness.api.CompactThreadResult;
import fun.fengwk.kkstudio.harness.api.EntryCleanup;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.RenameSessionCommand;
import fun.fengwk.kkstudio.harness.api.RenameThreadCommand;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.ThreadTreeNode;
import fun.fengwk.kkstudio.harness.api.ToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.ToolInputAcceptance;
import fun.fengwk.kkstudio.harness.api.ToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolApprovalCommand;
import fun.fengwk.kkstudio.harness.api.TurnToolInputSubmissionCommand;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.SessionEntryPage;
import fun.fengwk.kkstudio.harness.api.interaction.EnvironmentToolWait;
import fun.fengwk.kkstudio.harness.api.interaction.PendingEnvironmentWaitPage;
import fun.fengwk.kkstudio.harness.api.interaction.PendingInteractionPage;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.CompactThreadCommand;
import fun.fengwk.kkstudio.harness.api.thread.ExecutionRootFacts;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadHistory;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadSnapshot;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApproval;
import fun.fengwk.kkstudio.harness.api.tool.ToolFileMutationOrder;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionTurns;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitAbandonment;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinProjector;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.compaction.CompactionConfigProvider;
import fun.fengwk.kkstudio.harness.spi.store.EnvironmentToolWaitRow;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.UuidOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Root Harness command/control/query 平面：durable Agent Runtime 的同步公共入口。
 *
 * <p>同步控制操作通过短事务与规范锁序 Session -&gt; Thread -&gt; Commands -&gt; Driver 私有行 -&gt; ToolInvocation
 * siblings -&gt; Work 保证 durable 状态一致；手动压缩在同一短事务内完成 version 校验、candidate 构造、同库 resolve
 * 与提交。业务拒绝区分可恢复冲突与未找到；被破坏的持久化不变量（所有权错误、sibling 混合挂接、callIndex 不连续）仍为 {@link
 * IllegalStateException}。所有持久化时间取自事务的 {@link HarnessStore.Transaction#now()}。
 *
 * <p>本类实现 {@link #acceptCommands}（NEW_SESSION / NEW_THREAD / THREAD 单原语）、{@link #stop}、{@link
 * #submitToolInput}、{@link #decideToolApproval}、{@link #setThreadYolo}、{@link #renameThread}、{@link
 * #renameSession}、{@link #getSession}、{@link #manualCompactionAvailability}、{@link
 * #compactThread}、{@link #getThreadSnapshot}、 {@link #listThreadsBySession} 与 {@link
 * #getSessionEntries}。
 *
 * <p>只读规划事实与上述入口同源并从本门面暴露，调用方无需接触实现类：{@link #findCompactionTurnStart} （已关闭压缩 turn 的冻结元数据）。
 *
 * <p>Thread 控制请求值类型位于 {@code harness.api.thread}。
 */
@Slf4j
public final class HarnessRuntime {

  private static final Consumer<UUID> NO_OP_CANCELLER = ignored -> {};

  private final HarnessStore store;
  private final DriverRegistry driverRegistry;
  private final AcceptCommandsControl acceptCommandsControl;
  private final StopControl stopControl;
  private final ToolInputControl toolInputControl;
  private final ManualCompactionControl manualCompactionControl;
  private final ThreadSnapshotReader snapshotReader;
  private final ThreadTreeProjector treeProjector;
  private final ExecutionExitAbandonment exitAbandonment;
  private final InteractionPages interactionPages;
  private final Consumer<UUID> driverExecutionCanceller;
  private final Consumer<UUID> toolExecutionCanceller;

  /** 创建仅含 control 面的 Runtime，不承载本地 Driver/Tool execution。 */
  public HarnessRuntime(
      HarnessStore store,
      DriverRegistry driverRegistry,
      CompactionConfigProvider compactionConfigProvider) {
    this(store, driverRegistry, compactionConfigProvider, NO_OP_CANCELLER, NO_OP_CANCELLER);
  }

  /** 由具体 Driver/Processor wiring 与 local execution adapter 共用的构造方法。 */
  public HarnessRuntime(
      HarnessStore store,
      DriverRegistry driverRegistry,
      CompactionConfigProvider compactionConfigProvider,
      Consumer<UUID> driverExecutionCanceller,
      Consumer<UUID> toolExecutionCanceller) {
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
    this.acceptCommandsControl = new AcceptCommandsControl(store, driverRegistry);
    this.snapshotReader = new ThreadSnapshotReader(driverRegistry);
    this.treeProjector = new ThreadTreeProjector(store, driverRegistry);
    this.exitAbandonment = new ExecutionExitAbandonment(store);
    this.interactionPages = new InteractionPages(store);
    this.stopControl = new StopControl(store, driverRegistry);
    this.toolInputControl = new ToolInputControl(this.store);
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

  /**
   * 单个写原语原子接受一批 Commands 及其 Work：sealed {@link AcceptCommandsTarget} 定位 + ordered Commands。
   *
   * <p><b>NEW_SESSION</b>：调用方预分配 {@code sessionId}/{@code threadId}，在同一事务内插入 Session + ROOT +
   * Thread（version 0 / nextCommandSequence 1）+ preflight + Commands（sequence 从 1 起）+ THREAD Work，最后
   * version/next sequence 原子推进；任一步失败整个回滚。以 client threadId 做初始创建 replay：命中现有 Thread 后先按 immutable
   * sessionId KEY SHARE Session、再锁 Thread 复核（禁止混合 unlocked snapshot）；同 creation request hash + 同
   * Session 精确重放（返回现有接受事实，不写任何行），不同 hash 冲突为 {@link HarnessConflictReason#THREAD_ID_REUSED}。
   *
   * <p><b>NEW_THREAD</b>：<b>KEY SHARE</b> 锁既有 Session（不串行化同 Session 的 sibling 初始创建）、验证 start Entry
   * 属于该 Session、预分配 {@code threadId}，插入 Thread + preflight + Commands + Work；不复制 Entry（新 Thread
   * head 直接指向 start Entry）。初始创建 replay 语义与 NEW_SESSION 相同。
   *
   * <p>初始创建的 Session / Thread 名称由服务端派生（不来自请求）：Session 名称取初始 user-like 消息的首个非空文本内容（前 40 个 Unicode
   * 码点），无文本时回退为 {@code session-} + Session UUID 前 8 位；ROOT Thread 恒为 {@code main}；从 Entry 分支的新
   * Thread 名称恒为 {@code branch-} + Thread UUID 前 8 位。名称不参与 creation request hash，后续 rename 不改变该
   * hash。
   *
   * <p><b>THREAD</b>：先读 immutable {@code thread.sessionId} 并 KEY SHARE Session，再锁 Thread 复核；exact
   * ordered replay 查找必须先于任何 cursor/preflight admission。全新 batch 要求精确的 expected head + next sequence
   * cursor（否则 STALE_COMMAND_CURSOR），同事务调用 {@code preflight}（仅新 batch），预留连续 sequence 并请求 THREAD
   * Work。
   *
   * <p>命令 batch 的 shape admission 对所有 target 一致：允许一条 SET_EXECUTION 配置前缀且必须位于消息之前，整体必须以<b>恰一条</b>
   * user-like 输入结尾（USER_MESSAGE、USER 角色的 CUSTOM_MESSAGE）。运行时注入的 reminder 也是 USER
   * CUSTOM_MESSAGE，同样计入 user-like，因此 {@code [reminder, USER]} 是两条 user-like 而被拒。非法 batch 是请求校验错误，抛
   * {@link DomainException}。
   */
  public AcceptedCommands acceptCommands(
      AcceptCommandsCommand command, AcceptancePreflight preflight) {
    return acceptCommandsControl.acceptCommands(command, preflight);
  }

  /** Accepts explicit authorized input against an execution root. */
  public TurnReceipt submitTurn(TurnCommand command, AcceptancePreflight preflight) {
    return store.transaction(tx -> TurnAdmission.submit(tx, command, preflight, driverRegistry));
  }

  public Optional<TurnIdentity> findActiveTurn(UUID rootThreadId) {
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(rootThreadId)
                .filter(thread -> thread.id().equals(thread.rootThreadId()))
                .flatMap(thread -> Optional.ofNullable(TurnAdmission.current(tx, thread))));
  }

  /** Reads the active identity of the exact tool-owning Thread, including delegated children. */
  public Optional<TurnIdentity> findActiveThreadTurn(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx.threads()
                .find(threadId)
                .flatMap(thread -> Optional.ofNullable(TurnAdmission.current(tx, thread))));
  }

  /** Discovers roots in the given sessions without taking business row locks. */
  public List<UUID> findExecutionRoots(Collection<UUID> sessionIds) {
    return store.transaction(
        tx ->
            sessionIds.stream()
                .flatMap(sessionId -> tx.threads().listUserBySession(sessionId).stream())
                .filter(thread -> thread.id().equals(thread.rootThreadId()))
                .map(ThreadState::id)
                .distinct()
                .sorted(UuidOrder.COMPARATOR)
                .toList());
  }

  /** Pre-reads frozen authorization for an accepted append even after the target turn has ended. */
  public Optional<TurnIdentity> findAcceptedAppendAuthorization(TurnCommand.Append append) {
    return store.readSnapshot(tx -> TurnAdmission.acceptedAppendAuthorization(tx, append));
  }

  /** Resolves one registered remote shell execution; empty means it cannot authorize an action. */
  public Optional<ActiveToolExecution> findActiveToolExecution(UUID executionId) {
    return store.readSnapshot(tx -> ToolExecutionQuery.find(tx, executionId));
  }

  /**
   * 在一个事务内创建（或续用）Agent Thread、接受首批输入并登记任务票据：{@link AgentSpawner} 的事务入口，加入调用方已有的外层事务。 锁序与准入由 {@link
   * AgentSpawner} 与 {@link SpawnTickets} 承担；{@code preflight} 是调用方提供的同事务命令物化端口，只对全新 batch 调用。
   */
  public AcceptedCommands spawn(SpawnRequest request, AcceptancePreflight preflight) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(preflight, "preflight");
    return store.transaction(
        tx -> {
          AgentSpawner.lockForSpawn(tx, request);
          return AgentSpawner.spawn(tx, request, preflight, driverRegistry);
        });
  }

  /**
   * Creates the Session and its execution root in the caller's transaction. The placement hook
   * inserts the already-authorized product row after the Session FK exists, before first input
   * preflight. Neither hook runs on replay. No head CAS is needed for the new root.
   */
  public Optional<TurnReceipt> createSession(
      UUID sessionId,
      UUID threadId,
      String sessionName,
      BranchSettings initialSettings,
      OpeningTurn firstTurn,
      Consumer<UUID> insertPlacement,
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
      UUID sessionId,
      UUID threadId,
      String sessionName,
      UUID sourceThreadId,
      UUID turnEndEntryId,
      Consumer<UUID> insertPlacement,
      BiConsumer<UUID, List<Entry>> retainCopied) {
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
                retainCopied));
  }

  /** Creates a same-session execution root at the specified cut and accepts its first turn. */
  public TurnReceipt createExecutionBranch(
      UUID sourceThreadId,
      UUID expectedHeadEntryId,
      UUID turnEndEntryId,
      UUID threadId,
      String threadName,
      OpeningTurn firstTurn,
      AcceptancePreflight preflight) {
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
                driverRegistry));
  }

  /** 验证 source Thread 当前路径上的回合结束切点是否可用于分支。 */
  public void validateBranchCut(UUID source, UUID cut) {
    store.transaction(
        tx -> {
          ThreadCreations.validateBranchCut(tx, source, cut);
          return null;
        });
  }

  /** 在同一 Session 的可见回合切点创建无父执行根，不登记输入或 Work。 */
  public ThreadState createIdleBranch(
      UUID sourceThreadId, UUID turnEndEntryId, UUID threadId, String threadName) {
    return store.transaction(
        tx ->
            ThreadCreations.createIdleBranch(
                tx, sourceThreadId, turnEndEntryId, threadId, threadName));
  }

  /** 复制可见回合切点的有效上下文，资源回调在物理事务提交前执行。 */
  public ThreadState createIdleFork(
      UUID sourceThreadId,
      UUID turnEndEntryId,
      UUID sessionId,
      UUID threadId,
      String sessionName,
      BiConsumer<UUID, List<Entry>> retainCopiedResources) {
    Objects.requireNonNull(retainCopiedResources, "retainCopiedResources");
    return store.transaction(
        tx ->
            ThreadCreations.createIdleFork(
                tx,
                sourceThreadId,
                turnEndEntryId,
                sessionId,
                threadId,
                sessionName,
                retainCopiedResources));
  }

  /** 按 invocationId 读取固定 join receipt（未匹配时 receipt 字段为空）。 */
  public Optional<ThreadJoin> findJoin(UUID invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.transaction(tx -> tx.joins().find(invocationId));
  }

  /** 从已匹配的固定结果 head 和原始源 command 投影回执，不读取子线程当前 head。 */
  public Optional<ThreadJoinReceipt> projectJoinReceipt(UUID invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return store.transaction(
        tx ->
            tx.joins()
                .find(invocationId)
                .flatMap(join -> ThreadJoinProjector.INSTANCE.project(tx, join)));
  }

  /** Thread 的不可变执行根；Thread 不存在时为空。 */
  public Optional<UUID> findRootThreadId(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId).map(ThreadState::rootThreadId));
  }

  /** Reads an execution root's kind without opening its timeline. */
  public Optional<ThreadKind> findExecutionRootKind(UUID threadId) {
    return store.transaction(
        tx ->
            tx.threads()
                .find(threadId)
                .filter(thread -> thread.id().equals(thread.rootThreadId()))
                .map(ThreadState::kind));
  }

  /** 查询 Thread 的不可变 Session 归属；Thread 不存在时为空。 */
  public Optional<UUID> findThreadSessionId(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId).map(ThreadState::sessionId));
  }

  /** 查询 Thread 的当前 durable state；Thread 不存在时为空。 */
  public Optional<ThreadState> findThreadState(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId));
  }

  /**
   * Thread durable version 的窄查询：只读取 invalidation cursor，不装载 Entry 历史或运行时上下文。
   *
   * <p>Thread 不存在时为空；变更订阅据此对未知 Thread 失败，不向观察者暴露持久化实现。
   */
  public Optional<Long> findThreadVersion(UUID threadId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(tx -> tx.threads().find(threadId).map(ThreadState::version));
  }

  /** 查询 Session 是否存在。 */
  public boolean sessionExists(UUID sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    return store.transaction(tx -> tx.sessions().find(sessionId).isPresent());
  }

  /**
   * 深删 Session 闭包。调用方须持有产品 owner 锁，并确保回调和本操作加入同一物理事务。 两个回调分别在 Thread 删除前和每个 Entry/Session
   * 删除前执行，接收不可变的现存 Session ID 列表。 任一失败均向调用方传播并回滚事务；空输入不打开事务或调用回调。
   */
  public void deleteSessions(
      List<UUID> sessionIds,
      Consumer<List<UUID>> deleteRelations,
      Consumer<List<UUID>> releaseRefs) {
    List<UUID> ids = List.copyOf(sessionIds);
    Objects.requireNonNull(deleteRelations, "deleteRelations");
    Objects.requireNonNull(releaseRefs, "releaseRefs");
    if (ids.isEmpty()) {
      return;
    }
    store.transaction(
        tx -> {
          SessionDeletion.delete(tx, ids, deleteRelations, releaseRefs, driverRegistry);
          return null;
        });
  }

  /** 深删一个已结算的执行根及其后代，并在同一事务回收不可达历史。 */
  public void deleteThread(UUID rootThreadId, EntryCleanup cleanup) {
    deleteThread(rootThreadId, null, cleanup);
  }

  public void deleteThread(UUID rootThreadId, Long expectedVersion, EntryCleanup cleanup) {
    Objects.requireNonNull(rootThreadId, "rootThreadId");
    Objects.requireNonNull(cleanup, "cleanup");
    store.transaction(
        tx -> {
          SessionDeletion.deleteThread(tx, rootThreadId, expectedVersion, cleanup, driverRegistry);
          return null;
        });
  }

  /** Hold all participating trees before a caller combines multiple runtime operations. */
  public void lockExecutionTrees(Collection<UUID> roots) {
    store.transaction(
        tx -> {
          roots.stream().distinct().sorted(UuidOrder.COMPARATOR).forEach(tx.threads()::lockTree);
          return null;
        });
  }

  /** Caller holds the execution tree lock, preventing admission of new obligations. */
  public boolean executionSettled(UUID root, boolean requireRunnable) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(root);
          var roots = List.of(root);
          var members = tx.threads().listThreadIdsByRoots(roots);
          var facts =
              tx.threads().findExecutionFacts(roots, driverRegistry.readActiveWork(tx, members));
          return facts.stream()
              .findFirst()
              .map(
                  fact ->
                      !fact.hasWork()
                          && !fact.waitingForHuman()
                          && !fact.blocked()
                          && (!requireRunnable || !fact.stopped()))
              .orElse(!requireRunnable);
        });
  }

  /** 在一个一致读快照内按执行根批量读取投影所用事实。 */
  public List<ExecutionRootFacts> getExecutionRootFacts(Collection<UUID> rootThreadIds) {
    List<UUID> ids = List.copyOf(rootThreadIds);
    return ids.isEmpty()
        ? List.of()
        : store.readSnapshot(
            tx -> {
              List<UUID> threadIds = tx.threads().listThreadIdsByRoots(ids);
              return tx.threads()
                  .findExecutionFacts(ids, driverRegistry.readActiveWork(tx, threadIds));
            });
  }

  /** 用同一个不取领域锁的只读快照，读取目标 Thread 所属执行树的窄摘要。 */
  public List<ThreadTreeNode> getThreadTree(UUID threadId) {
    return treeProjector.project(threadId);
  }

  /**
   * 读取 Session 当前投影；不存在抛 not-found {@link DomainException}。
   *
   * <p>只读快照，不产生锁；用于读侧展示（名称 / 归属校验），不与后续写操作跨事务组合。
   */
  public Session getSession(UUID sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    return store.transaction(
        tx ->
            tx.sessions()
                .find(sessionId)
                .orElseThrow(
                    () ->
                        DomainException.notFound(
                            "session", "session " + sessionId + " does not exist")));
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
   * 在一个短 transaction 内直接重命名 Thread（isolated metadata mutation）。
   *
   * <p>只锁目标 Thread 自身：本操作仅改本行 name，不读写祖先、后代或其它 Thread，不需要执行树锁。锁 Thread 后先比较当前
   * name：与规范化后的请求值相同即按原样返回当前 Thread（no-op，不触碰 version、不创建 Command/Entry/Work、不请求 Work、不唤醒
   * processors）；否则仅替换 name 且 version 精确 +1、updatedAt 推进，复用 {@link
   * HarnessStore.Transaction#updateThread} 的既有行迁移/校验路径。不接收 expectedVersion：并发重命名为 last-commit-wins。
   */
  public ThreadState renameThread(RenameThreadCommand command) {
    return renameThread(command, null);
  }

  public ThreadState renameThread(RenameThreadCommand command, Long expectedVersion) {
    Objects.requireNonNull(command, "command");
    return store.transaction(
        tx -> {
          if (expectedVersion != null) {
            var found =
                tx.threads()
                    .find(command.threadId())
                    .orElseThrow(() -> DomainException.notFound("thread"));
            tx.sessions()
                .lockForUpdate(found.sessionId())
                .orElseThrow(() -> DomainException.notFound("session"));
          }
          ThreadState thread =
              tx.threads()
                  .lock(command.threadId())
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + command.threadId() + " does not exist"));
          if (expectedVersion != null && thread.version() != expectedVersion) {
            throw DomainException.versionConflict("thread", expectedVersion, thread.version());
          }
          if (thread.name().equals(command.name())) {
            return thread;
          }
          ThreadState updated = thread.renameThread(command.name(), tx.now());
          tx.threads().update(updated);
          return updated;
        });
  }

  /**
   * 在一个短 transaction 内直接更新执行根的 YOLO 开关。
   *
   * <p>只锁目标 Thread 自身：开关只写根行，不读写祖先、后代或其它 Thread，不需要执行树锁。锁目标行后先校验目标必须是执行根（{@code parentThreadId} 为
   * null）；子代理的有效开关取自执行根，不能维护独立开关。与请求值相同即按原样返回当前 Thread（网络重试 no-op，不触碰 version、不创建
   * Command/Entry/Work、不请求 Work），否则在最新锁定行上更新开关且 version 精确 +1，只修改根行。无关的执行 version
   * 推进不会拒绝本次写入，最后一次序列化写入生效。本操作绝不唤醒 processors，也不改写已冻结的 WAITING_APPROVAL、不回答问卷、不回滚已派发的工具。
   */
  public ThreadState setThreadYolo(SetThreadYoloCommand command) {
    return updateThreadYolo(command, null, null);
  }

  /** Sets the root switch only while the caller owns the specified accepted turn. */
  public ThreadState setTurnYolo(UUID threadId, UUID turnId, UUID actorId, boolean enabled) {
    return updateThreadYolo(
        new SetThreadYoloCommand(threadId, enabled),
        Objects.requireNonNull(turnId, "turnId"),
        Objects.requireNonNull(actorId, "actorId"));
  }

  private ThreadState updateThreadYolo(SetThreadYoloCommand command, UUID turnId, UUID actorId) {
    Objects.requireNonNull(command, "command");
    return store.transaction(
        tx -> {
          if (turnId != null) {
            ThreadTreeLocking.lockTreeAndAncestors(tx, command.threadId(), false, null);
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
          if (turnId != null) {
            TurnAdmission.requireActor(tx, thread, turnId, actorId);
          }
          if (thread.yoloEnabled() == command.enabled()) {
            return thread;
          }
          ThreadState updated = thread.setRootYolo(command.enabled(), tx.now());
          tx.threads().update(updated);
          return updated;
        });
  }

  /** 返回 Thread 当前的手动压缩可用性；结果是瞬时 projection，提交仍由 expectedVersion 做最终 CAS。 */
  public ManualCompactionAvailability manualCompactionAvailability(UUID threadId) {
    return manualCompactionControl.manualCompactionAvailability(threadId);
  }

  /**
   * 手动压缩控制：在单个短事务内以 expected version 校验、构造 candidate、同库同步 resolve 并原子提交 COMPACTION Turn 与 MODEL
   * Work。candidate 不先落库；提交成功后不依赖进程内 intent。
   */
  public CompactThreadResult compactThread(CompactThreadCommand command) {
    return manualCompactionControl.compactThread(command);
  }

  /**
   * 原子停止当前 live Turn、取消已入队 Commands，或重放一次先前 thread-owned Stop。
   *
   * <p>durable transaction 由 {@link StopControl} 持有。本地 Driver/Tool execution 的取消登记在该事务的物理 commit 之后
   * （{@code store.afterCommit}）：无外层事务时即 Stop 事务提交后，加入调用方外层事务时只在外层真正提交后触发，外层回滚则不取消。
   * 本地取消失败仅记录日志，无法改变已 commit 的结果。
   */
  public StopResult stop(StopCommand command) {
    Objects.requireNonNull(command, "command");
    StopControl.Commit commit =
        stopControl.stop(
            command,
            stopped -> {
              cancelLocalExecutions(
                  driverExecutionCanceller, "Driver", stopped.driverExecutionIds());
              cancelLocalExecutions(toolExecutionCanceller, "Tool", stopped.toolExecutionIds());
            });
    return commit.result();
  }

  /**
   * System-only revocation entry point. The caller must already hold the product qualification
   * guards. Selectors examine frozen turn identity and execution facts; they must not acquire
   * product locks or perform I/O.
   */
  public void stopRevokedTurns(Collection<UUID> rootThreadIds, Predicate<TurnIdentity> revoked) {
    stopRevokedTurns(rootThreadIds, revoked, (turn, fact) -> false);
  }

  /** Also marks generations with a revoked dependency that does not invalidate the whole turn. */
  public void stopRevokedTurns(
      Collection<UUID> rootThreadIds,
      Predicate<TurnIdentity> revoked,
      BiPredicate<TurnIdentity, ExecutionExitFact> revokedExecution) {
    if (!rootThreadIds.isEmpty()) {
      stopControl.stopRevokedTurns(
          rootThreadIds,
          revoked,
          revokedExecution,
          stopped -> {
            cancelLocalExecutions(driverExecutionCanceller, "Driver", stopped.driverExecutionIds());
            cancelLocalExecutions(toolExecutionCanceller, "Tool", stopped.toolExecutionIds());
          });
    }
  }

  /** Stops only the specified actor-owned turn; its stopRequestId replay is turn-checked. */
  public StopResult stopTurn(TurnStopCommand command) {
    Objects.requireNonNull(command, "command");
    StopControl.Commit commit =
        stopControl.stop(
            command,
            stopped -> {
              cancelLocalExecutions(
                  driverExecutionCanceller, "Driver", stopped.driverExecutionIds());
              cancelLocalExecutions(toolExecutionCanceller, "Tool", stopped.toolExecutionIds());
            });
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
      UUID threadId,
      UUID executionId,
      UUID actorId,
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
      UUID threadId, UUID executionId) {
    return exitAbandonment.findTarget(threadId, executionId);
  }

  /**
   * 在单个短 transaction 内接受（或精确 replay）一次人工输入提交。
   *
   * <p>锁序：Tree Advisory Lock -&gt; Session KEY SHARE -&gt; Thread -&gt; Model -&gt; Tool siblings
   * -&gt; Work。回答按 Invocation ID 锁定当前真实调用，校验它仍在 当前 TOOL_ACTIVE 上下文且为 WAITING_INPUT，再按冻结问卷（Assistant
   * ToolCall arguments）校验并规范化答案；结果与 submissionId / actor / acceptedAt 回执同事务落盘，并登记 THREAD Work 以物化
   * ToolResult。答案非法为 INPUT_SUBMISSION_INVALID，目标不适用为 INPUT_SUBMISSION_NOT_APPLICABLE，另一个提交身份或不同答案为
   * INPUT_SUBMISSION_MISMATCH；provenance 由触发 WAITING_INPUT 时的冻结 binding 决定，本入口绝不接受 approval。
   */
  public ToolInputAcceptance submitToolInput(ToolInputSubmissionCommand command) {
    return toolInputControl.submit(command);
  }

  /** Answers the invocation identified by questionId only while its actor-owned turn is active. */
  public ToolInputAcceptance submitTurnToolInput(TurnToolInputSubmissionCommand command) {
    return toolInputControl.submit(command);
  }

  /**
   * Count unfinished edit/write siblings after the requested invocation that target the same file.
   * This read-only query does not lock the Thread or load its Entry history.
   */
  public int countQueuedSameFileMutationsAfter(UUID invocationId) {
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
      Instant afterCreatedAt, UUID afterId, int limit) {
    return interactionPages.pendingInteractions(afterCreatedAt, afterId, limit);
  }

  /** 读取冻结环境的待领取调用候选，按根 + 环境聚合后按代表键分页。 */
  public PendingEnvironmentWaitPage listEnvironmentWaitCandidates(
      Instant afterRepresentativeCreatedAt, UUID afterRepresentativeInvocationId, int limit) {
    return interactionPages.environmentWaitCandidates(
        afterRepresentativeCreatedAt, afterRepresentativeInvocationId, limit);
  }

  /**
   * 读取一批调用的冻结环境、READY 状态和 Work 可领取性及时间边界，不判断环境在线状态。
   *
   * <p>它与 {@link #listEnvironmentWaitCandidates} 读同一 Work 事实、同一权威时间域，不做根+环境聚合。
   */
  public List<EnvironmentToolWait> listEnvironmentToolWaits(Collection<UUID> invocationIds) {
    Objects.requireNonNull(invocationIds, "invocationIds");
    if (invocationIds.isEmpty()) {
      return List.of();
    }
    List<UUID> ids = List.copyOf(invocationIds);
    return store.transaction(
        tx -> {
          List<EnvironmentToolWaitRow> rows = tx.tools().listEnvironmentWaits(ids);
          List<EnvironmentToolWait> waits = new ArrayList<>(rows.size());
          for (EnvironmentToolWaitRow row : rows) {
            waits.add(
                new EnvironmentToolWait(
                    row.invocationId(),
                    row.environmentId(),
                    row.invocationReady(),
                    row.workAvailable(),
                    row.workFreshnessAt()));
          }
          return List.copyOf(waits);
        });
  }

  /** 所有 READY 调用关联的冻结环境，包括尚未到期或仍有执行租约的 Work，供平台计算环境租约截止点。 */
  public List<EnvironmentId> listReadyToolEnvironments() {
    return store.transaction(tx -> tx.tools().listReadyToolEnvironments());
  }

  /** Work 可领取性下一次仅因时间推移可能变化的时刻。 */
  public Optional<Instant> findNextEnvironmentWorkChange() {
    return store.transaction(tx -> tx.tools().findNextEnvironmentWorkChange());
  }

  /**
   * 在单个短 transaction 内决策一次必需的 Tool approval。
   *
   * <p>只锁本 Thread 与本 Thread 的 Model/Tool：Thread -&gt; Model -&gt; Tool siblings -&gt;
   * Work，不取执行树锁；目标 approval 及其 owning Model 都属本 Thread，写回不涉及祖先或后代。未加锁的读仅用于发现不可变的 id/ownership 并选择
   * 稳定分支——approval 决策由 Thread 锁串行化，决策后即不可变。已决策 approval 在按规范顺序锁定 owning Model 与 target Tool 之后，通过
   * {@link ToolApproval#decide} 以新的 {@code now} 验证其作为精确 replay，并返回已锁定的当前 ToolInvocation（保留原始 {@code
   * decidedAt}，不要求当前 branch/status，不递增 version，不请求 Work）；任何不匹配均为 APPROVAL_DECISION_MISMATCH。
   */
  public ToolInvocation decideToolApproval(ToolApprovalCommand command) {
    return toolInputControl.decideApproval(command);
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
  public ThreadHistory getThreadHistory(UUID threadId) {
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
   * <p>只锁目标 Thread 与该 Thread 当前适用的 Commands/Driver 私有行/Tool 行，不取执行树锁；Thread 行锁串行化该 Thread
   * 的全部写入，Entry 不可变，因此同事务行锁已足以保证快照一致性，无需阻塞祖先或兄弟。当前状态与完整历史在同一事务读取。Driver generation checkpoint 可能在
   * Thread version 不变时推进；本方法仍返回事务内最新 checkpoint，调用方不得把 version 当作完整快照 ETag。
   */
  public ThreadSnapshot getThreadSnapshot(UUID threadId) {
    return getThreadSnapshot(threadId, null);
  }

  /**
   * 在一个事务中读取同一 Thread 的多份快照；每份按对应位置的游标裁剪 Entry，其他状态共用同一读取投影。
   *
   * <p>结果与 {@code afterEntryIds} 等长且顺序一致。元素为 null 时返回完整历史；head 游标返回空增量并保留当前状态；未知或非祖先游标回退为完整历史。
   * 空游标列表返回空列表。锁序与 {@link #getThreadSnapshot(UUID)} 相同。
   */
  public List<ThreadSnapshot> getThreadSnapshots(UUID threadId, List<UUID> afterEntryIds) {
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(afterEntryIds, "afterEntryIds");
    List<UUID> cursors = new ArrayList<>(afterEntryIds);
    if (cursors.isEmpty()) {
      return List.of();
    }
    return store.transaction(
        tx -> {
          ThreadState thread =
              tx.threads()
                  .lock(threadId)
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + threadId + " does not exist"));
          return snapshotReader.readAll(tx, thread, cursors);
        });
  }

  /**
   * 读取当前完整状态，并按 {@code afterEntryId} 返回历史切片。
   *
   * <p>游标为 null 时是完整历史。游标是祖先时只返回其后的 Entry，游标即 head 时列表为空且当前 checkpoint 仍是最新值。未知或不在链上的游标由 {@code
   * loadSlice} 返回完整历史且 base 为 null。锁序与 {@link #getThreadSnapshot(UUID)} 相同。
   */
  public ThreadSnapshot getThreadSnapshot(UUID threadId, UUID afterEntryId) {
    Objects.requireNonNull(threadId, "threadId");
    return store.transaction(
        tx -> {
          ThreadState thread =
              tx.threads()
                  .lock(threadId)
                  .orElseThrow(
                      () ->
                          DomainException.notFound(
                              "thread", "thread " + threadId + " does not exist"));
          return snapshotReader.read(tx, thread, afterEntryId);
        });
  }

  /** Reads an immutable prefix, rejecting an Entry from a different Session before loading it. */
  public EntryPath getSessionEntryPath(UUID sessionId, UUID entryId) {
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

  /** 读取 Session 的全部不可变 Entry（含非当前 head 路径上的历史分支）；Session 不存在抛 NotFound。 */
  public List<Entry> getSessionEntries(UUID sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    return store.transaction(
        tx -> {
          if (tx.sessions().find(sessionId).isEmpty()) {
            throw DomainException.notFound("session", "session " + sessionId + " does not exist");
          }
          return tx.entries().loadBySession(sessionId);
        });
  }

  /**
   * 在单个短事务内按存储追加顺序读取一页 Session Entry（含非当前 head 路径上的历史分支）。
   *
   * <p>{@code afterEntryId} 可为 null；非 null 时必须属于该 Session。Session 不存在抛 NotFound，游标非法或 limit
   * 非正抛校验错误。父节点先于子节点写入，因此分页不会让子节点先于父节点出现。
   */
  public SessionEntryPage listSessionEntryPage(UUID sessionId, UUID afterEntryId, int limit) {
    Objects.requireNonNull(sessionId, "sessionId");
    if (limit <= 0) {
      throw DomainException.validation("limit", "limit must be positive");
    }
    int probeSize = limit == Integer.MAX_VALUE ? limit : limit + 1;
    return store.transaction(
        tx -> {
          if (tx.sessions().find(sessionId).isEmpty()) {
            throw DomainException.notFound("session", "session " + sessionId + " does not exist");
          }
          if (afterEntryId != null
              && tx.entries()
                  .find(afterEntryId)
                  .filter(entry -> entry.sessionId().equals(sessionId))
                  .isEmpty()) {
            throw DomainException.validation("afterEntryId", "cursor must belong to the session");
          }
          List<Entry> rows = tx.entries().loadPageBySession(sessionId, afterEntryId, probeSize);
          boolean hasMore = rows.size() > limit;
          return new SessionEntryPage(hasMore ? rows.subList(0, limit) : rows, hasMore);
        });
  }

  /** 读取 Session 的全部 Thread（当前 projection），按确定性 id 序；Session 不存在抛 NotFound。 */
  public List<ThreadState> listThreadsBySession(UUID sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");
    return store.transaction(
        tx -> {
          if (tx.sessions().find(sessionId).isEmpty()) {
            throw DomainException.notFound("session", "session " + sessionId + " does not exist");
          }
          return tx.threads().listUserBySession(sessionId);
        });
  }

  /**
   * 只读压缩事实：返回 {@code path} 上以 {@code resultEntryId} 关闭的 COMPACTION turn 在 TURN_START 冻结的压缩元数据
   * （执行模型、预算、切分锚点与子执行身份的权威来源）。
   *
   * <p>结果 Entry 不在该路径上，或其 enclosing COMPACTION turn 关联已损坏时抛 {@link IllegalStateException}（fail
   * closed）；不返回空事实，也不回退到 Thread 当前 head。
   */
  public CompactionStart findCompactionTurnStart(EntryPath path, UUID resultEntryId) {
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(resultEntryId, "resultEntryId");
    return CompactionTurns.ofResult(path, resultEntryId).freezing();
  }

  /** 逐个 best-effort 取消本地执行；单个取消失败只记录日志，绝不中断其余取消，也不改变已 commit 的 Stop 结果。 */
  private static void cancelLocalExecutions(
      Consumer<UUID> canceller, String executionType, List<UUID> invocationIds) {
    for (UUID invocationId : invocationIds) {
      cancelLocalExecution(canceller, executionType, invocationId);
    }
  }

  private static void cancelLocalExecution(
      Consumer<UUID> canceller, String executionType, UUID invocationId) {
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
