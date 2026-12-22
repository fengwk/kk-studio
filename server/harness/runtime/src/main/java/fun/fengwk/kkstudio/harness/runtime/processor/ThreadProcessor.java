package fun.fengwk.kkstudio.harness.runtime.processor;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.runtime.DriverCommits;
import fun.fengwk.kkstudio.harness.runtime.ExecutionRootSession;
import fun.fengwk.kkstudio.harness.runtime.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.runtime.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionHistory;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContext;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadContextProbe;
import fun.fengwk.kkstudio.harness.runtime.thread.command.CommandHarvestReducer;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverActivity;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.ToolOutcomeAppender;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimLostSignal;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Target Thread processor：消费 dispatcher 已 claim 的 THREAD Work，每个 claim 恰好执行一个持久化 action 的
 * single-action reducer（KISS），下一 action 一律由同事务 {@code requestWork} 驱动，绝不内部循环。
 *
 * <p>处理流程：先用纯 {@link ThreadContextProbe} 把当前 Thread 分类为唯一的 live/historical 适用性上下文 （{@link
 * ThreadContext}，unlocked 读：Driver 状态按 (threadId, open TURN_START) 查找，Tool siblings 只在 generation
 * 结果恰为当前 Assistant head 时加载），再按上下文恰执行一个动作：(a) GENERATION_TERMINAL_PENDING —— head 恰为 basis 且未挂结果的
 * terminal Driver generation 原子 apply；(b) TOOL_TERMINAL_PENDING —— 当前 head 恰为本 Thread generation
 * 产出的 Assistant Entry、且其 Tool siblings 全部 terminal 时按 callIndex 原子 apply；(c) GENERATION_ACTIVE /
 * TOOL_ACTIVE —— 当前 applicable generation/tool 非 terminal 时完成 claim；(d) CONTINUATION_DUE ——启动
 * CONTINUATION；(e) queued USER_MESSAGE/CUSTOM_MESSAGE 存在时启动 INPUT Turn（IDLE_OR_HISTORICAL）；(f) 否则完成
 * claim。未闭合 open Turn 只在启动新 INPUT Turn 时被 normalization，绝不恢复 / 复用。不变量被破坏的形状由分类器以 ISE 拒绝，绝不降级为业务上下文。
 *
 * <p>Turn 启动在单个 store transaction 内完成：按 Session KEY SHARE -&gt; Thread 顺序加锁、读取 queued Command 快照与
 * cutoff、校验 claim、分配 candidate Entry ID 并构造完整合法 candidate EntryPath（不写任何持久化状态），随后在同一事务内同步调用 {@link
 * TurnResolver}。Resolved 请求先经 {@link ResolvedRequestValidator} 按 candidate branch 事实（route / model
 * / variant / tools / compaction）做机械一致性校验，再一次性原子提交 TURN_START + Message + Command markers + Thread
 * 更新 + Driver generation/Work（resolved）或 AssistantError + FAILED TURN_END（rejected）。因此不存在事务外
 * resolve、二次 head/Command CAS 或解析期 heartbeat：candidate 只在解析完成后写入同一事务，要么全部提交、要么全部回滚。
 *
 * <p>只有显式 typed {@link TurnResolveTransientException}（DB / 网络瞬断）会使当前事务完整回滚，随后由 {@link #process}
 * 在事务边界外按单一正失败延迟 reschedule；确定性 resolver 异常 / null / validator 契约失败都落成 durable AssistantError +
 * FAILED TURN_END。任何 claim 损失一律抛内部 {@link ClaimLostSignal} 使事务完整回滚（零部分写入）， 由 {@link #process} 映射为
 * LOST_OWNERSHIP。duplicate / stale THREAD claim 是 no-op。
 *
 * <p>锁序与最终所有权围栏（final fence）：Driver generation terminal apply / Tool sibling batch / resolve commit
 * 都在同一事务内先完成全部低序写入（Session KEY SHARE -&gt; Thread -&gt; Commands -&gt; Driver 私有行 -&gt;
 * ToolInvocation siblings），claimed THREAD Work 的最终所有权围栏最后执行；围栏失败抛出内部 {@link ClaimLostSignal}
 * 使事务完整回滚，再由 {@link #process} 映射为 LOST_OWNERSHIP，绝不存在带持久化变更的 LOST 提交。commit 与 applyDriver 在同层 Work
 * 中按 (type, id) 升序请求（先 THREAD wake 再 Driver / TOOL Work）。历史 / 非 applicable open Turn（head 不在
 * applicable 位置）在分类阶段只使用 unlocked 读，绝不先锁 Driver 私有行/Tool 再落到 Commands / INPUT normalization。
 *
 * <p>每次成功 action 都在同一事务 complete 当前 THREAD claim；下一 action 已确定时先 {@code requestWork(THREAD)} 再
 * complete，依赖 wakeVersion 保留新 wake。Driver generation terminal apply 按 planner 决策落地：active Tool
 * phase 仅为 READY 槽位请求 TOOL Work（全部 immediate terminal 则请求 THREAD 让 batch 分下一 claim 经
 * ToolTerminalPending 应用）；closed turn（COMPLETE 无 calls / CONTINUE / LENGTH 无 calls / FILTERED /
 * terminal failure / cancel / unknown / compaction 关闭结果）在同一事务追加 TURN_END
 * 与严格物化校验（attach-then-delete）并由 Driver complete/物化清理私有状态，且仅在已有 queued user demand、OVERFLOW
 * obligation、hard overflow 或 continuation obligation 已确定时请求 THREAD；完全结束的 idle run 不因 soft threshold
 * 自唤醒。失败 / 停止 / complete COMPACTION 由 planner 判定不 spin。CONTINUE 与 Tool sibling batch 同构： 固定先请求
 * THREAD 再 complete，下一 claim 才由 durable continuation 启动续写；Tool sibling batch 追加 outcome 后追加
 * continueModel=true TURN_END 并同事务删除 children。resolve commit 的 resolved 只请求 Driver Work，绝不因
 * deferred messages 制造无意义 THREAD claim （terminal apply 会按 queued 快照重建 wake）；rejected 只在仍保留合法
 * deferred messages 时先请求 THREAD 再 complete，绝不立即重排同一压缩。
 *
 * <p>压缩触发正交：soft threshold 在 continuation 边界或真实 user demand 到达时门控；hard overflow 立即压缩并只恢复一次。 压缩在隔离的同
 * Session COMPACTION branch Thread 中执行，父 Thread durable wait 且无父 generation。摘要完成后以单一 COMPACTION
 * 结果替换前缀；成功压缩继续 owner model。压缩消费零 queued Command，另一 Thread 拥有的共享历史 turn 不压缩， COMPACTION
 * 子执行树内绝不再次规划压缩。
 */
@Slf4j
public final class ThreadProcessor {

  /** 确定性 resolver 失败落成的稳定 durable AssistantError：不泄露 raw cause，只说明本轮规划失败与恢复方式。 */
  private static final AssistantError DETERMINISTIC_FAILURE =
      new AssistantError(
          "TURN_RESOLVE_FAILED",
          "Turn planning failed before the model was invoked. Send a new message to retry.");

  private static final AssistantError MISSING_IDENTITY =
      new AssistantError("TURN_IDENTITY_REQUIRED", "The turn has no frozen execution identity.");

  /** 请求无法放入模型上下文且已无可压缩前缀（或压缩后的唯一重试仍放不下）。 */
  private static final AssistantError CONTEXT_BUDGET_EXCEEDED =
      new AssistantError(
          "CONTEXT_LIMIT",
          "The conversation does not fit the model context window and cannot be compacted further. Reduce the attached context or start a new conversation.");

  private final HarnessStore store;
  private final DriverRegistry driverRegistry;
  private final ThreadProcessorConfig config;
  private final TurnPlanBuilder planBuilder = new TurnPlanBuilder();
  private final CompactionGate compactionGate;
  private final TurnCommitter turnCommitter;
  private final OwnerTurnSettlement ownerTurnSettlement;
  private final CommandHarvestReducer settingsReducer = new CommandHarvestReducer();
  private final ThreadAdmissionGuard admissionGuard = new ThreadAdmissionGuard();
  private final ThreadContextProbe threadContextProbe;
  private final ThreadLifecycleCoordinator coordinator;

  public ThreadProcessor(
      HarnessStore store, DriverRegistry driverRegistry, ThreadProcessorConfig config) {
    this.store = Objects.requireNonNull(store, "store");
    this.driverRegistry = Objects.requireNonNull(driverRegistry, "driverRegistry");
    this.config = Objects.requireNonNull(config, "config");
    this.turnCommitter = new TurnCommitter(driverRegistry);
    this.threadContextProbe = new ThreadContextProbe(driverRegistry);
    this.coordinator = new ThreadLifecycleCoordinator();
    this.compactionGate = new CompactionGate(config.compactionProvider());
    this.ownerTurnSettlement = new OwnerTurnSettlement(driverRegistry);
  }

  /**
   * 处理一次 dispatcher 已 claim 的 THREAD Work（single-action 持久化 reducer）。
   *
   * <p>先用 Work-only 短事务验证 claim 当前真实 owned，再进 per-thread admission guard（同一 claim 重复 / 并发投递一律 LOST
   * no-op；不同 token 在前序 action 尚未结束时同样 LOST，不抢占 guard）。随后恰执行一次持久化 action：分类、构造 candidate turn
   * plan、同事务 resolve 与提交都在同一个 store transaction 内完成。action 在事务内完成当前 claim；下一 action 已确定时先 {@code
   * requestWork(THREAD)} 再 complete。事务内最终所有权围栏（final fence）失败抛出的 {@link ClaimLostSignal}
   * 在事务完整回滚后在此捕获并映射为 LOST_OWNERSHIP；显式 typed {@link TurnResolveTransientException} 同样在事务回滚后按既有语义
   * reschedule。
   */
  public ThreadProcessResult process(ClaimedWork claim) {
    Objects.requireNonNull(claim, "claim");
    if (claim.target().type() != WorkTargetType.THREAD) {
      throw new IllegalArgumentException(
          "ThreadProcessor requires a THREAD work claim, got " + claim.target());
    }
    Duration resolveFailureDelay = config.resolveFailureDelayProvider().get();
    UUID threadId = claim.target().id();
    UUID token = claim.leaseToken();
    if (!claimOwned(claim)) {
      return ThreadProcessResult.LOST_OWNERSHIP;
    }
    if (!admissionGuard.tryAdmit(threadId, token)) {
      return ThreadProcessResult.LOST_OWNERSHIP;
    }
    try {
      step(claim);
      return ThreadProcessResult.COMPLETED;
    } catch (ClaimLostSignal lost) {
      return ThreadProcessResult.LOST_OWNERSHIP;
    } catch (TurnResolveTransientException transientFailure) {
      // 事务已因 typed transient 回滚，candidate 尚未落库；只有此显式类型允许在事务边界外受控重排。
      log.warn(
          "turn resolver infrastructure unavailable for thread {}; rescheduling its work",
          threadId,
          transientFailure);
      return rescheduleIfOwned(claim, resolveFailureDelay)
          ? ThreadProcessResult.RESCHEDULED
          : ThreadProcessResult.LOST_OWNERSHIP;
    } finally {
      admissionGuard.release(threadId, token);
    }
  }

  /**
   * 单 action 短事务：锁 Session KEY SHARE -&gt; Thread -&gt;（Commands -&gt; Model -&gt; Tool）-&gt;
   * Work，按固定优先级分类并恰执行一个 durable action。Turn 分支在同一事务内构造 candidate、同步 resolve、校验并提交，不存在跨事务的 plan 返回。
   */
  private void step(ClaimedWork claim) {
    store.transaction(
        tx -> {
          stepTx(tx, claim);
          return null;
        });
  }

  private void stepTx(HarnessStore.Transaction tx, ClaimedWork claim) {
    ThreadState thread = ThreadLifecycleCoordinator.lockThreadWithParent(tx, claim.target().id());
    if (thread == null) {
      throw new ClaimLostSignal();
    }
    // 等待 Thread 锁期间，原 owner 可能提交更新；取得锁后再冻结本事务的权威时间。
    Instant now = tx.now();
    EntryPath path = tx.entries().loadPath(thread.headEntryId());
    Optional<Entry> openTurn = path.openTurnStart();
    if (openTurn.isPresent() && openTurn.get().payload() instanceof TurnStartPayload startPayload) {
      UUID ticketId = OwnerTurnSettlement.ticketId(thread, startPayload);
      if (ticketId != null) {
        ownerTurnSettlement.settle(
            tx, claim, thread, path, startPayload, ticketId, openTurn.get(), now);
        return;
      }
    }
    // A queued append can retain its wake after the logical end. The managed Local scope
    // and its remote children each need independent exit evidence before collecting it.
    // 保留此物理退出围栏：逻辑 TURN_END 后 liveExecution 已为空，活动判据只能给出 EXIT_PENDING，
    // 不能区分应在此等待的 LOCAL_TURN/REMOTE 与不阻止普通输入的其它退出事实。
    if (openTurn.isEmpty()
        && tx.exits().loadUnconfirmed(thread.id()).stream()
            .anyMatch(
                fact ->
                    fact.kind() == ExecutionExitKind.LOCAL_TURN
                        || (fact.kind() == ExecutionExitKind.REMOTE
                            && tx.exits()
                                .find(fact.parentExecutionId())
                                .filter(parent -> parent.kind() == ExecutionExitKind.LOCAL_TURN)
                                .isPresent()))) {
      WorkClaims.complete(tx, claim);
      return;
    }
    // 安全边界先应用全部分支设置并追加 SETTINGS 快照。
    // STOPPED 线程只结算设置，不恢复执行；存在 open turn 时保留冻结请求。
    if (path.openTurnStart().isEmpty() && applyPendingSettings(tx, claim, thread, path, now)) {
      return;
    }
    if (openTurn.isEmpty()
        && !thread.executionControl().isStopped()
        && !ThreadInputDemand.hasInputDemand(tx, thread)
        && applyPassiveNotifications(tx, claim, thread, path, now)) {
      return;
    }
    // STOPPED 是持久的执行控制：停止后只固化通知，绝不自动启动模型；只有显式新人工/可信输入在 accept 阶段恢复
    // RUNNABLE 后才会再次进入这里。残留 claim 在这里完成 fencing，不产生任何 durable mutation。
    if (thread.executionControl().isStopped()) {
      WorkClaims.complete(tx, claim);
      return;
    }
    // 唯一的 live/historical 适用性来源：不变量被破坏的形状由分类器以 ISE 拒绝，绝不降级为业务上下文。
    EntryCurrentState currentState = EntryCurrentState.from(path);
    ThreadContext context = threadContextProbe.probe(tx, thread, currentState);
    AgentDriver driver = driverRegistry.of(path.baseSettings());
    switch (context) {
      case ThreadContext.GenerationTerminalPending pending -> {
        // 锁序 Thread -> Commands -> Driver：判断 pre-existing queued message 必须在 lock Driver 前加载。
        boolean hasQueuedMessage =
            tx.commands().loadQueued(thread.id()).stream()
                .anyMatch(command -> command.type().isMessage() || command.type().isNotification());
        LockedDriverState driverState =
            driver.lockState(DriverCommits.storageOf(tx, driver.id()), thread, currentState);
        GenerationProjection projection = driverState.projection();
        if (openTurn.isEmpty()
            || !(openTurn.get().payload() instanceof TurnStartPayload start)
            || !thread.id().equals(start.ownerThreadId())
            || !thread.headEntryId().equals(path.head().id())
            || driverState.activity() != DriverActivity.RESPONSE_PENDING
            || !driverState.atBasis(path.head().id())
            || projection == null
            || !openTurn.get().id().equals(projection.turnStartEntryId())
            || !Objects.equals(pending.driverState().generationId(), driverState.generationId())) {
          throw new IllegalStateException("locked driver state no longer matches the pending turn");
        }
        applyGeneration(tx, claim, thread, path, driverState, now, hasQueuedMessage, driver);
      }
      case ThreadContext.GenerationActive ignored -> WorkClaims.complete(tx, claim);
      case ThreadContext.ToolTerminalPending pending -> {
        // 锁序 Thread -> Driver -> Tools：公共工具批次不要求 Driver generation；Driver 只在存在时参与附加校验。
        LockedDriverState driverState =
            driver.lockState(DriverCommits.storageOf(tx, driver.id()), thread, currentState);
        List<ToolInvocation> lockedSiblings =
            tx.tools().lockByAssistantEntry(pending.assistant().id());
        applyToolBatch(
            tx,
            claim,
            thread,
            path,
            driverState,
            pending.assistant(),
            pending.calls(),
            lockedSiblings,
            now,
            driver);
      }
      case ThreadContext.ToolActive pending -> ToolDispatch.dispatchQueuedTools(
          tx, claim, thread, pending.assistant());
      case ThreadContext.ContinuationDue ignored -> {
        // compact 工具只排队：批次结束后的第一个安全边界按手动压缩规则整理同一历史，再消费后续输入。
        CompactionPreparation compactRequest = compactionGate.compactTool(thread, path);
        if (compactRequest != null) {
          planStep(
              tx,
              claim,
              thread,
              path,
              TurnStartReason.COMPACTION,
              compactRequest,
              executionIdentity(path),
              now);
          return;
        }
        // 已关闭 turn 是安全边界：有序消费完整输入快照，让预算提醒、用户 steering 与 child completion
        // 不必等自动续作彻底停止。
        if (ThreadInputDemand.hasInputDemand(tx, thread)
            && driver.allowsQueuedInputHarvest(
                DriverCommits.storageOf(tx, driver.id()), thread, path)) {
          planStep(tx, claim, thread, path, TurnStartReason.INPUT, now);
          return;
        }
        planStep(tx, claim, thread, path, TurnStartReason.CONTINUATION, now);
      }
      case ThreadContext.IdleOrHistorical ignored -> {
        // 已物化但位于输入水位之后的系统通知仍需普通输入处理：需求只按本 Thread 自己的 Command 判定（fork 不继承源邮箱，
        // 压缩改写 head 也不会丢失该需求）。
        boolean userDemand = ThreadInputDemand.hasInputDemand(tx, thread);
        if (userDemand
            && driver.allowsQueuedInputHarvest(
                DriverCommits.storageOf(tx, driver.id()), thread, path)) {
          planStep(tx, claim, thread, path, TurnStartReason.INPUT, now);
          return;
        }
        ExecutionExitLedger.settleClosedTurn(tx, thread, driverRegistry);
        WorkClaims.complete(tx, claim);
      }
    }
  }

  /**
   * 安全边界上应用 queued 的全部 standalone 设置（SET_EXECUTION）：从整段 queued snapshot 按原序 提取这些命令，归约成完整 {@link
   * BranchSettings} 快照并 append 一个 {@link SettingsPayload} Entry，标记命令 applied（指向该 SETTINGS Entry）后推进
   * head。绝不打开 / 关闭 Turn、绝不发起 Driver generation，也绝不 resume STOPPED Thread——只有显式新输入才会 恢复 RUNNABLE。
   *
   * <p>从整段 snapshot 提取而非前导前缀：{@code [USER, SET_MODEL]} 这类交错必须让设置先于任何 input / 压缩生效，同时保留设置内部
   * 相对顺序；其它输入仍 queued 且输入水位不前进，随后的 INPUT / CONTINUATION 按原序消费，绝不跳过尚未处理的输入。
   *
   * <p>返回 false 表示没有可应用的设置，调用方继续正常分类。
   */
  private boolean applyPendingSettings(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      Instant now) {
    List<ThreadCommand> queued = tx.commands().loadQueued(thread.id());
    AgentDriver driver = driverRegistry.of(path.baseSettings());
    if (!driver.allowsQueuedInputHarvest(DriverCommits.storageOf(tx, driver.id()), thread, path)) {
      return false;
    }
    List<ThreadCommand> settings = new ArrayList<>();
    for (ThreadCommand command : queued) {
      if (isStandaloneSetting(command.type())) {
        settings.add(command);
      }
    }
    if (settings.isEmpty()) {
      return false;
    }
    BranchSettings applied = settingsReducer.reduce(thread.id(), path.baseSettings(), settings);
    UUID settingsEntryId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                settingsEntryId,
                thread.sessionId(),
                path.head().id(),
                new SettingsPayload(applied, thread.id()),
                now));
    List<ThreadCommand> consumed = new ArrayList<>(settings.size());
    for (ThreadCommand command : settings) {
      consumed.add(command.markApplied(settingsEntryId));
    }
    tx.commands().update(consumed);
    tx.threads().update(thread.advanceHead(settingsEntryId, now));
    // final fence 最后执行：损失抛内部信号整事务回滚，绝无带 mutation 的 LOST 提交。
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    // STOPPED 上只落 durable 设置，不唤醒：显式新输入才是恢复 RUNNABLE 的唯一入口。
    if (!thread.executionControl().isStopped()) {
      tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    }
    tx.work().complete(claim);
    return true;
  }

  /** Record non-waking receipts only at a closed-step boundary, without starting a model. */
  private boolean applyPassiveNotifications(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      Instant now) {
    AgentDriver driver = driverRegistry.of(path.baseSettings());
    if (!driver.allowsQueuedInputHarvest(DriverCommits.storageOf(tx, driver.id()), thread, path)) {
      return false;
    }
    List<ThreadCommand> receipts =
        tx.commands().loadQueued(thread.id()).stream()
            .filter(
                command ->
                    command.payload() instanceof NotificationCommandPayload notification
                        && !notification.wakesModel())
            .toList();
    if (receipts.isEmpty()) {
      return false;
    }
    UUID head = thread.headEntryId();
    List<ThreadCommand> applied = new ArrayList<>();
    for (ThreadCommand command : receipts) {
      var notification = (NotificationCommandPayload) command.payload();
      UUID entryId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  entryId,
                  thread.sessionId(),
                  head,
                  new NotificationPayload(
                      notification.notificationId(),
                      notification.kind(),
                      notification.sourceThreadId(),
                      notification.message(),
                      notification.job()),
                  now));
      applied.add(command.markApplied(entryId));
      head = entryId;
    }
    tx.commands().update(applied);
    ThreadState advanced =
        thread.advanceHeadAndInputThroughSequence(head, receipts.getLast().sequence(), now);
    tx.threads().update(advanced);
    ExecutionExitLedger.settleClosedTurn(tx, advanced, driverRegistry);
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    tx.work().complete(claim);
    return true;
  }

  /** standalone 设置即 branch settings。 */
  private static boolean isStandaloneSetting(ThreadCommandType type) {
    return type.isSetting();
  }

  /**
   * Terminal Driver generation 原子应用（Thread -&gt; Driver -&gt; Tool -&gt; Work 锁序），单 action
   * 恰好执行一次并完成 claim。结果物化、attempt 审计与私有 terminal 行清理全部由 Driver 在同一事务内完成；Runtime 只推进公共 Thread、结算 Join
   * 与规划 Work。
   */
  private void applyGeneration(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      LockedDriverState driverState,
      Instant now,
      boolean hasQueuedMessage,
      AgentDriver driver) {
    DriverApplied applied =
        driver.applyResponse(
            thread, path, driverState, DriverCommits.of(tx, driver.id(), thread.id()));
    UUID head = applied.headEntryId();
    UUID finalAnswerEntryId = applied.finalAnswerEntryId();
    boolean terminal = applied.terminal();
    boolean continueModel = applied.continueModel();
    boolean toolPhase = applied.toolPhase();
    List<ToolInvocation> invocations = applied.toolInvocations();
    // 公共 Assistant 追加器允许 Driver 在同一事务内推进 head；只接受精确的新 head，不能覆盖其版本。
    ThreadState current = tx.threads().find(thread.id()).orElseThrow();
    ThreadState advancedThread;
    if (current.headEntryId().equals(head)) {
      advancedThread = current;
    } else {
      if (!current.equals(thread)) {
        throw new IllegalStateException(
            "driver changed the thread without applying its declared head");
      }
      advancedThread = thread.advanceHead(head, now);
      tx.threads().update(advancedThread);
    }
    boolean requestThread = false;
    if (!toolPhase) {
      EntryPath endPath = tx.entries().loadPath(head);
      if (applied.outcome() == TurnEndOutcome.FAILED
          && startOverflowCompaction(tx, claim, advancedThread, endPath, now)) {
        return;
      }
      requestThread = continueModel || hasQueuedMessage;
      if (continueModel) {
        coordinator.remindSoftBudgetIfDue(tx, advancedThread, endPath, now);
      }
      if (terminal) {
        ThreadLifecycleCoordinator.matchAndDeliverTerminalJoins(
            tx, advancedThread, head, finalAnswerEntryId, now, false, driverRegistry);
      }
    }
    // final fence 最后执行：损失抛内部信号，整事务回滚，绝无带 mutation 的 LOST 提交。
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    if (toolPhase) {
      boolean readyRequested = ToolDispatch.dispatchReadyTools(tx, invocations);
      if (!readyRequested) {
        requestThread = true;
      }
    }
    if (requestThread) {
      tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    }
    tx.work().complete(claim);
  }

  /**
   * Tool sibling 原子应用：全部 terminal 才执行，按 callIndex 追加 effects + ToolResult，再追加 COMPLETED
   * TURN_END(continueModel=true)；同一事务删除全部 child ToolInvocation，并由 Driver 完成附加校验与私有状态清理。
   */
  private void applyToolBatch(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      LockedDriverState driverState,
      Entry assistant,
      List<ToolCallMessageContent> calls,
      List<ToolInvocation> siblings,
      Instant now,
      AgentDriver driver) {
    if (calls.size() != siblings.size()) {
      throw new IllegalStateException(
          "tool sibling count must match the assistant tool calls of entry " + assistant.id());
    }
    UUID turnStartEntryId =
        path.openTurnStart()
            .orElseThrow(() -> new IllegalStateException("tool batch requires an open TURN_START"))
            .id();
    for (int i = 0; i < siblings.size(); i++) {
      ToolInvocation sibling = siblings.get(i);
      if (sibling.callIndex() != i
          || !sibling.threadId().equals(thread.id())
          || !sibling.turnStartEntryId().equals(turnStartEntryId)
          || !sibling.assistantEntryId().equals(assistant.id())
          || !sibling.status().isTerminal()) {
        throw new IllegalStateException(
            "tool siblings changed under lock for assistant entry " + assistant.id());
      }
    }
    UUID parentId = path.head().id();
    for (ToolInvocation sibling : siblings) {
      parentId =
          ToolOutcomeAppender.append(tx, path.root().sessionId(), parentId, sibling, now)
              .headEntryId();
    }
    UUID turnEndId = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                turnEndId,
                path.root().sessionId(),
                parentId,
                new TurnEndPayload(turnStartEntryId, TurnEndOutcome.COMPLETED, true, null, null),
                now));
    tx.tools().deleteByIds(siblings.stream().map(ToolInvocation::id).toList());
    ThreadState advanced = thread.advanceHead(turnEndId, now);
    tx.threads().update(advanced);
    // Driver 回调必须看到已提交的 Thread head，并用原 path 校验已挂接结果。
    driver.completeToolBatch(
        thread, path, driverState, siblings, DriverCommits.of(tx, driver.id(), thread.id()));
    EntryPath updatedPath = tx.entries().loadPath(turnEndId);
    coordinator.remindSoftBudgetIfDue(tx, advanced, updatedPath, now);
    if (tx.work().lockClaimed(claim).isEmpty()) {
      throw new ClaimLostSignal();
    }
    tx.work().request(new WorkTarget(WorkTargetType.THREAD, thread.id()));
    tx.work().complete(claim);
  }

  /** 在步骤事务内构造 candidate 并立即在同一事务内 resolve、校验、提交；不返回任何跨事务 plan。 */
  private void planStep(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      TurnStartReason reason,
      Instant now) {
    planStep(tx, claim, thread, path, reason, null, null, now);
  }

  private void planStep(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      TurnStartReason reason,
      CompactionPreparation preparation,
      TurnIdentity inheritedIdentity,
      Instant now) {
    // 分类与构造同事务：classifier 已确认的 precondition 在此不可达，泄露即为不变量失败，fail closed 绝不循环重试。
    // 回合之间可追加已物化系统通知；续写义务锚点必须看到通知之前的 TURN_END。
    if (reason == TurnStartReason.CONTINUATION
        && (path.openTurnStart().isPresent()
            || !(path.headIgnoringTrailingControlEntries().payload() instanceof TurnEndPayload end
                && end.continueModel()))) {
      throw new IllegalStateException(
          "continuation preconditions changed under the same transaction for thread "
              + thread.id());
    }
    List<ThreadCommand> queued = tx.commands().loadQueued(thread.id());
    // claim 已在 process 入口用 Work-only 事务验证；本事务不提前锁 Work（否则会在低序 Entry / Driver 私有行之前
    // 取得高序 WORK 锁并破坏锁序）。最终 commit fence 在全部低序 mutation 后校验所有权，失败即整体回滚。
    // 最小事实：INPUT 可以没有任何 queued 输入，只要本 Thread 有尚未接纳的已物化通知；这些通知已在历史里，不重复写 entry。
    boolean pendingNotificationInput =
        reason == TurnStartReason.INPUT && ThreadInputDemand.hasUnconsumedNotification(tx, thread);
    TurnStartReason plannedReason =
        thread.kind() == ThreadKind.COMPACTION
            ? switch (reason) {
              case INPUT -> TurnStartReason.COMPACTION_BRANCH_INPUT;
              case CONTINUATION -> TurnStartReason.COMPACTION_BRANCH_CONTINUATION;
              default -> throw new IllegalStateException(
                  "COMPACTION threads cannot start " + reason + " turns");
            }
            : reason;
    boolean continuation =
        reason == TurnStartReason.CONTINUATION
            || reason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION;
    List<ThreadCommand> pendingAppliedNotifications =
        reason == TurnStartReason.INPUT
            ? tx.commands()
                .loadAppliedNotificationsAfter(thread.id(), thread.inputThroughSequence())
            : List.of();
    TurnPlan plan =
        planBuilder.build(
            thread.id(),
            path,
            plannedReason,
            continuation && !queuedInputHarvestAllowed(tx, thread, path) ? List.of() : queued,
            thread.nextCommandSequence() - 1,
            tx::nextId,
            now,
            preparation,
            pendingNotificationInput,
            pendingAppliedNotifications,
            inheritedIdentity);
    resolveAndCommitTx(tx, claim, thread, path, plan, now);
  }

  /**
   * 在调用方已锁定 Session / Thread 的同一事务内同步解析并原子提交：candidate Entry 只存在于内存，Resolver 直接消费其预分配
   * ID，不要求也未写入任何持久化 plan。只有显式 typed {@link TurnResolveTransientException} 向上抛出， 由 {@link #process}
   * 在事务回滚后受控重排（candidate 零写入）；确定性 resolver 异常 / null 结果 / validator 契约失败都转为 durable AssistantError
   * + FAILED TURN_END 并结算 Join，绝不无限重排，也不把 raw cause 写入 durable。
   */
  private boolean queuedInputHarvestAllowed(
      HarnessStore.Transaction tx, ThreadState thread, EntryPath path) {
    AgentDriver driver = driverRegistry.of(path.baseSettings());
    return driver.allowsQueuedInputHarvest(DriverCommits.storageOf(tx, driver.id()), thread, path);
  }

  private void resolveAndCommitTx(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      TurnPlan plan,
      Instant now) {
    var start = (TurnStartPayload) plan.candidatePath().openTurnStart().orElseThrow().payload();
    TurnIdentity identity = start.identity();
    if (identity == null || !thread.id().equals(start.ownerThreadId())) {
      turnCommitter.commit(tx, claim, thread, plan, new TurnResolution.Rejected(MISSING_IDENTITY));
      return;
    }
    AgentDriver driver = driverRegistry.of(identity);
    TurnResolution resolution;
    try {
      resolution =
          driver.resolveTurn(
              ExecutionRootSession.resolve(tx, thread),
              thread,
              plan.candidatePath(),
              plan.preparation(),
              DriverCommits.storageOf(tx, driver.id()));
    } catch (TurnResolveTransientException transientFailure) {
      throw transientFailure;
    } catch (RuntimeException deterministicFailure) {
      log.warn(
          "turn resolver failed deterministically for thread {}; failing the turn",
          plan.threadId(),
          deterministicFailure);
      resolution = new TurnResolution.Rejected(DETERMINISTIC_FAILURE);
    }
    if (resolution == null) {
      log.warn("turn resolver returned null for thread {}; failing the turn", plan.threadId());
      resolution = new TurnResolution.Rejected(DETERMINISTIC_FAILURE);
    }
    if (resolution instanceof TurnResolution.CompactionRequired required) {
      if (plan.reason() == TurnStartReason.COMPACTION) {
        // 压缩 turn 已运行在压缩子执行内：再次要求压缩会让同一路径无限重规划，属于 Driver 契约违背。
        // 与其它确定性 resolver 失败一样落 durable FAILED，避免 lease 过期后反复重试同一请求。
        log.warn(
            "driver {} returned CompactionRequired for a COMPACTION turn on thread {};"
                + " failing the turn",
            driver.id(),
            thread.id());
        resolution = new TurnResolution.Rejected(DETERMINISTIC_FAILURE);
      } else {
        // 当前 INPUT / CONTINUATION 尚未提交；用它之前的历史判定重试窗口，不区分上次压缩的 trigger。
        if (thread.constraints().allowAutoCompaction()
            && !CompactionHistory.isPostCompactionRetry(
                path, CompactionHistory.latestClosedTurn(path))) {
          CompactionPreparation preparation =
              compactionGate.preparation(
                  path, CompactionTrigger.THRESHOLD, required.conversationContextWindow());
          if (preparation != null) {
            planStep(
                tx, claim, thread, path, TurnStartReason.COMPACTION, preparation, identity, now);
            return;
          }
        }
        resolution = new TurnResolution.Rejected(CONTEXT_BUDGET_EXCEEDED);
      }
    }
    turnCommitter.commit(tx, claim, thread, plan, resolution);
  }

  /**
   * 失败请求若由上下文溢出导致，立即在同一事务内启动一次 OVERFLOW 压缩；压缩成功后 owner 以普通 CONTINUATION 重试同一输入。
   *
   * <p>压缩后的重试再次溢出时不再压缩，保留真实失败。返回 {@code true} 表示已启动压缩并完成 claim。
   */
  private boolean startOverflowCompaction(
      HarnessStore.Transaction tx,
      ClaimedWork claim,
      ThreadState thread,
      EntryPath path,
      Instant now) {
    CompactionPreparation preparation = compactionGate.overflowRecovery(thread, path);
    if (preparation == null) {
      return false;
    }
    planStep(
        tx,
        claim,
        thread,
        path,
        TurnStartReason.COMPACTION,
        preparation,
        executionIdentity(path),
        now);
    return true;
  }

  private static TurnIdentity candidateIdentity(EntryPath path) {
    return path.openTurnStart()
        .filter(entry -> entry.payload() instanceof TurnStartPayload)
        .map(entry -> ((TurnStartPayload) entry.payload()).identity())
        .orElse(null);
  }

  private static TurnIdentity executionIdentity(EntryPath path) {
    TurnIdentity identity = candidateIdentity(path);
    if (identity != null) {
      return identity;
    }
    Entry referenced = EntryCurrentState.from(path).referencedTurnStartEntry();
    return referenced != null && referenced.payload() instanceof TurnStartPayload start
        ? start.identity()
        : null;
  }

  /** Work-only 前置校验：仅锁 Work 行验证 claim 当前真实 owned。 */
  private boolean claimOwned(ClaimedWork claim) {
    return Boolean.TRUE.equals(store.transaction(tx -> !tx.work().lockClaimed(claim).isEmpty()));
  }

  /** 原子 reschedule：同一事务内校验 claim 仍 owned，失败表示 lost。 */
  private boolean rescheduleIfOwned(ClaimedWork claim, Duration delay) {
    return Boolean.TRUE.equals(
        store.transaction(
            tx -> {
              if (tx.work().lockClaimed(claim).isEmpty()) {
                return false;
              }
              tx.work().reschedule(claim, delay);
              return true;
            }));
  }
}
