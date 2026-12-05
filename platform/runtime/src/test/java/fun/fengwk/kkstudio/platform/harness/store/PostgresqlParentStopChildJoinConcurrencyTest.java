package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreCallProbe.wrap;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.StopResult;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.BuiltinStore;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * 真实 PostgreSQL / Testcontainers 事务环境下父线程 Stop 与子线程 Terminal/Join 交付的并发与事务回滚测试。
 *
 * <p>核心验证点：
 *
 * <ul>
 *   <li><b>Tree Lock 互斥与阻塞</b>：PG 事务级 advisory 锁 {@code lockTree(rootThreadId)} 保证同一执行树的父级 Stop 与子级
 *       Terminal Apply 严格互斥串行化，子级 processor 必须阻塞等待父级 Stop 事务提交；
 *   <li><b>Stop 优先场景下的交付物化</b>：父级 Stop 提交后，子级后续执行观察到 STOPPED 边界，Join 凭据恰好交付一次并被物化为父级历史 NOTIFICATION
 *       Entry（保留通知、不唤醒模型、不重复交付）；
 *   <li><b>Terminal 优先场景下的通知保留</b>：子级 Terminal Apply 先提交完成 Join 交付（入队 NOTIFICATION）后，父级 Stop 在 Stop
 *       事务内将该通知物化为历史 Entry 并标记 APPLIED，保持版本、交付序列与事实一致；
 *   <li><b>无 Arbitrary Sleep 与确定性 Barrier</b>：全流程通过 {@link CountDownLatch} 编排并发交错时序；
 *   <li><b>全事务原子回滚</b>：子级 Terminal 崩溃或父级 Stop CAS 冲突时，整个 PostgreSQL 事务完整回滚，释放锁且无孤儿或污染数据残留。
 * </ul>
 */
class PostgresqlParentStopChildJoinConcurrencyTest {

  private static final String REQUEST_HASH = CREATION_REQUEST_HASH;

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, prep) -> null),
            () -> new CompactionConfig(20_000));
  }

  private static EntryPayload userMessagePayload(String text) {
    return new MessagePayload(AgentMessage.user(text), null, null);
  }

  private record ExecutionTreeFixture(
      UUID sessionId,
      UUID rootEntryId,
      UUID parentThreadId,
      UUID childThreadId,
      UUID turnStartId,
      UUID userMsgId,
      UUID modelId,
      UUID joinInvocationId) {}

  private ExecutionTreeFixture seedParentAndChild(Instant now, boolean modelSucceeded) {
    return store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID parentThreadId = tx.nextId();

          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          tx.threads()
              .insert(
                  new ThreadState(
                      parentThreadId,
                      sessionId,
                      null,
                      rootEntryId,
                      REQUEST_HASH,
                      "parent-thread",
                      parentThreadId,
                      false,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      now,
                      now));

          UUID childThreadId = tx.nextId();
          UUID turnStartId = tx.nextId();
          UUID userMsgId = tx.nextId();

          tx.entries()
              .insert(
                  new Entry(
                      turnStartId,
                      sessionId,
                      rootEntryId,
                      resolvedTurnStartPayload(childThreadId),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      userMsgId, sessionId, turnStartId, userMessagePayload("calculate 1+1"), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      sessionId,
                      parentThreadId,
                      userMsgId,
                      REQUEST_HASH,
                      "child-thread",
                      parentThreadId,
                      false,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      now,
                      now));

          UUID childCommandKey = tx.nextId();
          UserMessageCommandPayload cmdPayload =
              new UserMessageCommandPayload(AgentMessage.user("calculate 1+1"));
          ThreadCommand childCmd =
              new ThreadCommand(
                  childThreadId,
                  1L,
                  cmdPayload,
                  childCommandKey,
                  REQUEST_HASH,
                  null,
                  null,
                  null,
                  now);
          tx.commands().insert(List.of(childCmd));
          tx.commands()
              .update(List.of(StoreTestSupport.withConsumedTurnStart(childCmd, turnStartId)));

          UUID modelId = tx.nextId();
          ModelRequestSpec request = succeededRequest();
          ProviderResponse response = StoreTestSupport.assistantResponse();
          ModelInvocation model =
              new ModelInvocation(
                  modelId,
                  childThreadId,
                  turnStartId,
                  userMsgId,
                  request,
                  ModelInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  null,
                  List.of(),
                  now,
                  now,
                  null,
                  null);
          builtin(store, tx).insertModelInvocation(model);
          var running = model.markRunning(now);
          builtin(store, tx).updateModelInvocation(running);
          if (modelSucceeded) {
            var succeeded = running.succeed(response, running.streamCheckpoint(), now);
            builtin(store, tx).updateModelInvocation(succeeded);
          }

          UUID joinInvocationId = tx.nextId();
          tx.joins()
              .insert(
                  new ThreadJoin(
                      joinInvocationId,
                      REQUEST_HASH,
                      parentThreadId,
                      childThreadId,
                      1L,
                      "subagent-calculator",
                      10,
                      0L,
                      null,
                      null,
                      null,
                      now,
                      now,
                      JoinDelivery.NOTIFY_PARENT,
                      null));

          tx.work().request(new WorkTarget(WorkTargetType.THREAD, childThreadId));

          return new ExecutionTreeFixture(
              sessionId,
              rootEntryId,
              parentThreadId,
              childThreadId,
              turnStartId,
              userMsgId,
              modelId,
              joinInvocationId);
        });
  }

  private ThreadProcessor createThreadProcessor(Instant now, ScheduledExecutorService scheduler) {
    TurnResolver resolver =
        (threadId, rootSessionId, path, preparation) ->
            new TurnResolver.Rejected(
                new AssistantError("RESOLVER_REJECT", "no continuation in test"));
    return new ThreadProcessor(
        store,
        builtinRegistry(store, resolver),
        new ThreadProcessorConfig(() -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));
  }

  private static HarnessStore latchingTreeLockStore(
      HarnessStore delegate,
      UUID targetRoot,
      CountDownLatch treeLockedLatch,
      CountDownLatch canCommitLatch) {
    ThreadLocal<BuiltinStore.Transaction> active = new ThreadLocal<>();
    return (HarnessStore)
        Proxy.newProxyInstance(
            HarnessStore.class.getClassLoader(),
            new Class<?>[] {HarnessStore.class, BuiltinStore.class},
            (proxy, method, args) -> {
              if (method.getDeclaringClass() == BuiltinStore.class
                  && method.getName().equals("in")) {
                if (active.get() == null || active.get() != args[0]) {
                  throw new IllegalArgumentException("transaction is not owned by this test store");
                }
                return active.get();
              }
              if (method.getName().equals("transaction")) {
                @SuppressWarnings("unchecked")
                Function<HarnessStore.Transaction, Object> callback =
                    (Function<HarnessStore.Transaction, Object>) args[0];
                return delegate.transaction(
                    tx -> {
                      BuiltinStore.Transaction rawTransaction = ((BuiltinStore) delegate).in(tx);
                      BuiltinStore.Transaction wrapped =
                          (BuiltinStore.Transaction)
                              wrap(
                                  rawTransaction,
                                  (call, next) -> {
                                    // Runtime owns driver-storage lookup, not the Builtin view.
                                    if ("driverStorage".equals(call.operation())) {
                                      return tx.driverStorage(
                                          (String) call.argument(0), (Class<?>) call.argument(1));
                                    }
                                    Object res = next.invoke();
                                    if ("threads.lockTree".equals(call.operation())
                                        && targetRoot.equals(call.argument(0))) {
                                      treeLockedLatch.countDown();
                                      try {
                                        if (!canCommitLatch.await(10, TimeUnit.SECONDS)) {
                                          throw new IllegalStateException(
                                              "timeout on canCommitLatch");
                                        }
                                      } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        throw new IllegalStateException(e);
                                      }
                                    }
                                    return res;
                                  });
                      active.set(wrapped);
                      try {
                        return callback.apply(wrapped);
                      } finally {
                        active.remove();
                      }
                    });
              }
              return method.invoke(delegate, args);
            });
  }

  @Test
  void advisoryTreeLockBlocksConcurrentChildProcessorUntilParentStopCommitsOnPostgres()
      throws Exception {
    // 测试意图：验证在真实 PostgreSQL 事务中，父线程 Stop 率先获取 Tree Advisory Lock 时，
    // 并发执行的子线程 ThreadProcessor 在尝试获取同树祖先锁时会被 PostgreSQL 事务锁强制阻塞；
    // 直到父级 Stop 事务提交后，子级 Processor 解除阻塞继续执行，并确认 Join 凭据被物化为已停止父级历史且不重复交付。
    Instant now = T1;
    // 子线程处于 RUNNING 状态，父级 Stop 可顺利停止并取消子级
    ExecutionTreeFixture fixture = seedParentAndChild(now, false);

    ClaimedWork childClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30)))
            .orElseThrow();

    CountDownLatch parentTreeLocked = new CountDownLatch(1);
    CountDownLatch parentCanCommit = new CountDownLatch(1);
    CountDownLatch childProcessorStarted = new CountDownLatch(1);
    CountDownLatch childProcessorFinished = new CountDownLatch(1);

    HarnessStore latchingStore =
        latchingTreeLockStore(store, fixture.parentThreadId(), parentTreeLocked, parentCanCommit);
    HarnessRuntime latchingRuntime =
        new HarnessRuntime(
            latchingStore,
            builtinRegistry(latchingStore, (t, rootSessionId, p, c) -> null),
            () -> new CompactionConfig(20_000));

    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      ThreadProcessor processor = createThreadProcessor(now, scheduler);

      UUID stopRequestId = UUID.randomUUID();
      Future<StopResult> stopFuture =
          executor.submit(
              () ->
                  latchingRuntime.stop(
                      new StopCommand(fixture.parentThreadId(), stopRequestId, 0)));

      // 等待父级 Stop 拿到 PG 树级 advisory lock
      assertTrue(parentTreeLocked.await(10, TimeUnit.SECONDS));

      // 线程 2：子级 ThreadProcessor 执行 claim，其内部 lockThreadWithParent 会尝试获取同一根节点的 tree lock
      Future<ThreadProcessResult> childFuture =
          executor.submit(
              () -> {
                childProcessorStarted.countDown();
                try {
                  return processor.process(childClaim);
                } finally {
                  childProcessorFinished.countDown();
                }
              });

      assertTrue(childProcessorStarted.await(10, TimeUnit.SECONDS));

      // 关键断言：子级 processor 正在被 PostgreSQL advisory lock 阻塞，无法在短时间内完成
      assertThrows(
          TimeoutException.class,
          () -> childFuture.get(150, TimeUnit.MILLISECONDS),
          "Child processor must be blocked on PostgreSQL tree advisory lock held by parent stop transaction");
      assertEquals(1L, childProcessorFinished.getCount(), "Child processor must still be waiting");

      // 允许父级 Stop 事务提交
      parentCanCommit.countDown();
      StopResult stopResult = stopFuture.get(10, TimeUnit.SECONDS);
      assertNotNull(stopResult);
      assertFalse(stopResult.replayed());

      // 父级 Stop 提交后，子级 Processor 应该立即解除阻塞并执行完成
      ThreadProcessResult childResult = childFuture.get(10, TimeUnit.SECONDS);
      assertNotNull(childResult);

      // 验证 PostgreSQL 中的最终状态：父线程 STOPPED，已停止父级收到的交付通知按 authoritative 语义直接物化为
      // 历史 NOTIFICATION Entry（不唤醒模型、不进入活跃队列），显式停止边界作为其祖先保留在路径上。
      ThreadState parentState =
          store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
      assertEquals(ThreadExecutionControl.STOPPED, parentState.executionControl());
      EntryPath parentPath =
          store.transaction(tx -> tx.entries().loadPath(parentState.headEntryId()));
      NotificationPayload parentNotification =
          assertInstanceOf(NotificationPayload.class, parentPath.head().payload());
      assertEquals(fixture.childThreadId(), parentNotification.sourceThreadId());
      TurnEndPayload parentEnd = stoppedBoundary(parentPath);
      assertEquals(TurnEndReason.USER_STOP, parentEnd.reason());

      // 子线程同样被递归 Stop
      ThreadState childState =
          store.transaction(tx -> tx.threads().find(fixture.childThreadId()).orElseThrow());
      EntryPath childPath =
          store.transaction(tx -> tx.entries().loadPath(childState.headEntryId()));
      TurnEndPayload childEnd = assertInstanceOf(TurnEndPayload.class, childPath.head().payload());
      assertEquals(TurnEndOutcome.STOPPED, childEnd.outcome());

      // 父线程命令队列中不得存在未协同的活跃自定义消息
      List<ThreadCommand> parentCommands =
          store.transaction(
              tx -> {
                tx.threads().lock(fixture.parentThreadId());
                return tx.commands().loadQueued(fixture.parentThreadId());
              });
      assertTrue(
          parentCommands.isEmpty()
              || parentCommands.stream().allMatch(c -> c.state() == ThreadCommandState.CANCELLED),
          "Parent commands must not have active custom messages after stop");

      // Join 凭据恰好交付一次并物化为已停止父级历史；不产生可唤醒模型的活跃命令
      ThreadJoin join =
          store.transaction(tx -> tx.joins().find(fixture.joinInvocationId()).orElseThrow());
      assertEquals(1L, join.deliveryCommandSequence());
      assertEquals(
          1L,
          parentPath.entries().stream()
              .filter(entry -> entry.payload() instanceof NotificationPayload)
              .count(),
          "stopped parent must materialize exactly one delivery notification");
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void childTerminalApplyDeliversReceiptOnceThenParentStopCancelsQueuedDeliveryOnPostgres() {
    // 测试意图：验证子线程率先执行 Terminal Apply 并成功闭合 Turn 时：
    // 1. 在同一个 PostgreSQL 事务内Join 凭据被原子匹配并向父级注入唯一的 NOTIFICATION 回执命令；
    // 2. 紧接着父线程执行 Stop 时，父级在原子 Stop 事务内将该已入队但未消费的回执命令物化为历史 NOTIFICATION
    //    Entry 并标记 APPLIED（保留通知、不唤醒模型），且 Join 凭据的 deliveryCommandSequence 保持原值，不发生重复交付或序列错乱。
    Instant now = T1;
    ExecutionTreeFixture fixture = seedParentAndChild(now, true);

    ClaimedWork childClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30)))
            .orElseThrow();

    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      ThreadProcessor processor = createThreadProcessor(now, scheduler);

      // 第一步：子线程消费 claim，执行 Terminal Model Apply
      ThreadProcessResult result = processor.process(childClaim);
      assertEquals(ThreadProcessResult.COMPLETED, result);

      // 验证 PostgreSQL 数据库中的中间状态：Join 已匹配，父线程已有 1 条入队 NOTIFICATION
      ThreadState childState =
          store.transaction(tx -> tx.threads().find(fixture.childThreadId()).orElseThrow());
      assertEquals(ThreadExecutionControl.RUNNABLE, childState.executionControl());

      ThreadJoin matchedJoin =
          store.transaction(tx -> tx.joins().find(fixture.joinInvocationId()).orElseThrow());
      assertTrue(matchedJoin.matched());
      assertNotNull(matchedJoin.terminalEntryId());
      assertEquals(1L, matchedJoin.deliveryCommandSequence());

      ThreadState parentState =
          store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
      assertEquals(ThreadExecutionControl.RUNNABLE, parentState.executionControl());
      assertEquals(2L, parentState.nextCommandSequence());

      List<ThreadCommand> parentQueued =
          store.transaction(
              tx -> {
                tx.threads().lock(fixture.parentThreadId());
                return tx.commands().loadQueued(fixture.parentThreadId());
              });
      assertEquals(1, parentQueued.size());
      ThreadCommand queuedCmd = parentQueued.get(0);
      assertEquals(ThreadCommandType.NOTIFICATION, queuedCmd.type());
      assertEquals(fixture.joinInvocationId(), queuedCmd.idempotencyKey());
      assertEquals(1L, queuedCmd.sequence());
      assertEquals(ThreadCommandState.QUEUED, queuedCmd.state());

      NotificationCommandPayload payload =
          assertInstanceOf(NotificationCommandPayload.class, queuedCmd.payload());
      assertEquals(fixture.childThreadId(), payload.sourceThreadId());
      assertNotNull(payload.message());

      // 第二步：对父线程发起 Stop
      UUID stopRequestId = UUID.randomUUID();
      StopResult stopResult =
          runtime.stop(
              new StopCommand(fixture.parentThreadId(), stopRequestId, parentState.version()));
      assertFalse(stopResult.replayed());

      // 验证 PostgreSQL 数据库中的最终状态：父线程 STOPPED，已入队的系统通知在 Stop 事务内被物化为历史
      // NOTIFICATION Entry 并标记 APPLIED（保留通知、不唤醒模型），停止边界保留在通知之前。
      ThreadState stoppedParent =
          store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
      assertEquals(ThreadExecutionControl.STOPPED, stoppedParent.executionControl());
      EntryPath parentPath =
          store.transaction(tx -> tx.entries().loadPath(stoppedParent.headEntryId()));
      NotificationPayload parentNotification =
          assertInstanceOf(NotificationPayload.class, parentPath.head().payload());
      assertEquals(fixture.childThreadId(), parentNotification.sourceThreadId());
      TurnEndPayload parentEnd = stoppedBoundary(parentPath);
      assertEquals(stopRequestId, parentEnd.closeRequestId());

      ThreadCommand appliedCmd =
          store.transaction(
              tx ->
                  tx.commands()
                      .findByIdempotencyKey(fixture.parentThreadId(), fixture.joinInvocationId())
                      .orElseThrow());
      assertEquals(ThreadCommandState.APPLIED, appliedCmd.state());
      assertEquals(parentPath.head().id(), appliedCmd.appliedEntryId());
      assertNull(appliedCmd.stopRequestId());

      // Join 凭据交付序列号依然是 1（精确一次交付，没有二次修改）
      ThreadJoin finalJoin =
          store.transaction(tx -> tx.joins().find(fixture.joinInvocationId()).orElseThrow());
      assertEquals(1L, finalJoin.deliveryCommandSequence());
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void concurrentParentStopAndChildTerminalSerializeDeterministicallyWithoutDuplicateDelivery()
      throws Exception {
    // 测试意图：高并发竞争测试：父线程 Stop 与子线程 Terminal Apply 几乎同时并发启动，
    // 验证通过 PG Advisory Tree Lock 能够无死锁、无异常地完成串行化，且 Join 凭据交付命令至多 1 次，绝对不会产生重复交付。
    Instant now = T1;
    ExecutionTreeFixture fixture = seedParentAndChild(now, true);

    ClaimedWork childClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30)))
            .orElseThrow();

    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      ThreadProcessor processor = createThreadProcessor(now, scheduler);

      CountDownLatch startBarrier = new CountDownLatch(1);
      UUID stopRequestId = UUID.randomUUID();

      Future<StopResult> stopFuture =
          executor.submit(
              () -> {
                startBarrier.await();
                return runtime.stop(new StopCommand(fixture.parentThreadId(), stopRequestId, 0));
              });

      Future<ThreadProcessResult> childFuture =
          executor.submit(
              () -> {
                startBarrier.await();
                return processor.process(childClaim);
              });

      // 同时释放两线程
      startBarrier.countDown();

      try {
        StopResult stopResult = stopFuture.get(10, TimeUnit.SECONDS);
        assertNotNull(stopResult);
      } catch (ExecutionException e) {
        // 子终态先交付时父 version 已前进；只有明确的 CAS 冲突允许重读后发起停止。
        DomainException conflict = assertInstanceOf(DomainException.class, e.getCause());
        assertEquals(DomainErrorCode.CONFLICT, conflict.code());
        assertEquals(HarnessConflictReason.STALE_VERSION.name(), conflict.reason());
        ThreadState current =
            store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
        assertNotNull(
            runtime.stop(
                new StopCommand(fixture.parentThreadId(), stopRequestId, current.version())));
      }

      ThreadProcessResult childResult = childFuture.get(10, TimeUnit.SECONDS);
      assertNotNull(childResult);

      // 两个串行顺序最终都停止父节点，通知已物化，不留下 queued 工作。
      List<ThreadCommand> allParentCommands =
          store.transaction(
              tx -> {
                tx.threads().lock(fixture.parentThreadId());
                return tx.commands().loadQueued(fixture.parentThreadId());
              });
      assertTrue(allParentCommands.isEmpty(), "Stopped parent must not retain queued commands");

      // 校验同一 invocationId 的交付命令至多 1 条，且从未重复物化为多条通知历史
      ThreadCommand notification =
          store.transaction(
              tx ->
                  tx.commands()
                      .findByIdempotencyKey(fixture.parentThreadId(), fixture.joinInvocationId())
                      .orElseThrow());
      assertEquals(ThreadCommandState.APPLIED, notification.state());
      ThreadState finalParent =
          store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
      EntryPath finalParentPath =
          store.transaction(tx -> tx.entries().loadPath(finalParent.headEntryId()));
      assertEquals(
          1L,
          finalParentPath.entries().stream()
              .filter(entry -> entry.payload() instanceof NotificationPayload)
              .count(),
          "Parent history must contain exactly one delivery notification");
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void abortedChildTerminalTransactionRollsBackEntirelyLeavingPostgresConsistent() {
    // 测试意图：验证子线程 Terminal Apply 事务在执行到一半因异常中断（回滚）时，
    // PostgreSQL 能够回滚全部未提交的数据变更（不残留部分 Entry、不修改 Join 状态、不向父级注入虚假命令），
    // 释放锁后后续重试能够完整且幂等地重新完成单次交付。
    Instant now = T1;
    ExecutionTreeFixture fixture = seedParentAndChild(now, true);

    // 模拟子线程 Terminal 事务中途失败回滚
    assertThrows(
        RuntimeException.class,
        () ->
            store.transaction(
                tx -> {
                  // 1. 拿树锁与行锁
                  tx.threads().lockTree(fixture.parentThreadId());
                  tx.sessions().lockForKeyShare(fixture.sessionId()).orElseThrow();
                  tx.threads().lock(fixture.parentThreadId()).orElseThrow();
                  ThreadState child = tx.threads().lock(fixture.childThreadId()).orElseThrow();

                  // 2. 插入部分 Entry
                  UUID partialEntryId = tx.nextId();
                  tx.entries()
                      .insert(
                          new Entry(
                              partialEntryId,
                              fixture.sessionId(),
                              child.headEntryId(),
                              userMessagePayload("partial text"),
                              now));
                  tx.threads().update(child.advanceHead(partialEntryId, now));

                  // 3. 故意抛出异常中断事务
                  throw new RuntimeException("simulated database crash during terminal apply");
                }));

    // 验证 PostgreSQL 中所有数据完整回滚，毫无残留
    ThreadState childAfterRollback =
        store.transaction(tx -> tx.threads().find(fixture.childThreadId()).orElseThrow());
    assertEquals(fixture.userMsgId(), childAfterRollback.headEntryId());
    assertEquals(0L, childAfterRollback.version());

    ThreadJoin joinAfterRollback =
        store.transaction(tx -> tx.joins().find(fixture.joinInvocationId()).orElseThrow());
    assertFalse(joinAfterRollback.matched());
    assertNull(joinAfterRollback.deliveryCommandSequence());

    List<ThreadCommand> parentCommands =
        store.transaction(
            tx -> {
              tx.threads().lock(fixture.parentThreadId());
              return tx.commands().loadQueued(fixture.parentThreadId());
            });
    assertTrue(parentCommands.isEmpty());

    // 随后通过正常的 ThreadProcessor 重新消费，验证可干净地成功完成
    ClaimedWork childClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30)))
            .orElseThrow();

    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      ThreadProcessor processor = createThreadProcessor(now, scheduler);
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(childClaim));

      ThreadJoin finalJoin =
          store.transaction(tx -> tx.joins().find(fixture.joinInvocationId()).orElseThrow());
      assertTrue(finalJoin.matched());
      assertEquals(1L, finalJoin.deliveryCommandSequence());
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void staleVersionParentStopRollsBackEntireTransactionLeavingTreeUntouchedOnPostgres() {
    // 测试意图：验证父级 Stop 在遭遇 expectedVersion 过期（CAS 冲突）时，
    // 抛出 STALE_VERSION 异常并将整棵执行树在 PostgreSQL 中的所有修改完整回滚。
    Instant now = T1;
    ExecutionTreeFixture fixture = seedParentAndChild(now, true);

    // 外部并发修改推进父版本
    store.transaction(
        tx -> {
          ThreadState parent = tx.threads().lock(fixture.parentThreadId()).orElseThrow();
          tx.threads().update(parent.touchVersion(T3));
          return null;
        });

    // 传入旧版本 expectedVersion = 0 发起 Stop
    DomainException conflict =
        assertThrows(
            DomainException.class,
            () -> runtime.stop(new StopCommand(fixture.parentThreadId(), UUID.randomUUID(), 0)));
    assertEquals(DomainErrorCode.CONFLICT, conflict.code());
    assertEquals(HarnessConflictReason.STALE_VERSION.name(), conflict.reason());

    // 验证 PostgreSQL 中父子线程状态未被 Stop 破坏
    ThreadState parent =
        store.transaction(tx -> tx.threads().find(fixture.parentThreadId()).orElseThrow());
    assertEquals(1L, parent.version());
    assertEquals(fixture.rootEntryId(), parent.headEntryId());

    ThreadState child =
        store.transaction(tx -> tx.threads().find(fixture.childThreadId()).orElseThrow());
    assertEquals(0L, child.version());
    assertEquals(fixture.userMsgId(), child.headEntryId());
  }

  /** 返回路径上最后一个 STOPPED TURN_END；不存在则断言失败。 */
  private static TurnEndPayload stoppedBoundary(EntryPath path) {
    TurnEndPayload boundary = null;
    for (Entry entry : path.entries()) {
      if (entry.payload() instanceof TurnEndPayload end
          && end.outcome() == TurnEndOutcome.STOPPED) {
        boundary = end;
      }
    }
    assertNotNull(boundary, "path must retain a STOPPED TURN_END boundary");
    return boundary;
  }
}
