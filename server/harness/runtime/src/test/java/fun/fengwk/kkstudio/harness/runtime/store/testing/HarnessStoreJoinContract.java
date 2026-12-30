package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.insertChildEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobLimits;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.StoppedThreadReceipt;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.spi.store.ChildJobFacts;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.store.WorkStore.JobWait;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** ThreadJoin 契约记录与执行树事务锁原语约束测试。 */
public abstract class HarnessStoreJoinContract {

  private HarnessStore store;
  private Baseline baseline;

  @BeforeEach
  void setUp() {
    store = createStore();
    baseline = seedThreadBaseline(store);
  }

  protected abstract HarnessStore createStore();

  private Long createChildThread(Long parentThreadId, Long sessionId, Long rootEntryId) {
    return store.transaction(
        tx -> {
          Long childId = tx.nextId();
          // 子代理记录父 Thread 的不可变执行根，而非中间父节点。
          Long rootThreadId =
              parentThreadId == null
                  ? childId
                  : tx.threads().find(parentThreadId).orElseThrow().rootThreadId();
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      sessionId,
                      parentThreadId,
                      rootEntryId,
                      null,
                      "child-thread",
                      rootThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return childId;
        });
  }

  private void insertCommand(Long threadId, long sequence, UUID idempotencyKey) {
    inTransaction(
        store,
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          tx.commands().insert(List.of(command(threadId, sequence, idempotencyKey)));
          // 测试种子必须保持 nextCommandSequence 领先于已写 sequence，测试辅助才能仅凭已分配区间读取历史。
          if (thread.nextCommandSequence() <= sequence) {
            tx.threads()
                .update(
                    thread.reserveCommandSequences(
                        Math.toIntExact(sequence + 1 - thread.nextCommandSequence()), T0));
          }
        });
  }

  private static ThreadJoin initialJoin(
      Long invocationId, Long parentThreadId, Long childThreadId, long sourceCommandSequence) {
    return initialJoin(invocationId, parentThreadId, childThreadId, sourceCommandSequence, T0, T0);
  }

  private static ThreadJoin initialJoin(
      Long invocationId,
      Long parentThreadId,
      Long childThreadId,
      long sourceCommandSequence,
      Instant createdAt,
      Instant updatedAt) {
    return joinReceipts(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        null,
        null,
        null,
        createdAt,
        updatedAt);
  }

  /** 构造直接 owner 结算义务 Join；除 delivery 外与普通父 Join 相同。 */
  private static ThreadJoin settleOwnerJoin(
      Long invocationId, Long parentThreadId, Long childThreadId, long sourceCommandSequence) {
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        null,
        null,
        null,
        T0,
        T0,
        JoinDelivery.SETTLE_OWNER_TURN,
        "Agent task",
        "call-1");
  }

  /** 构造携带显式 terminal / final answer / delivery 凭据的 Join，用于终止状态与不可变性校验。 */
  private static ThreadJoin joinReceipts(
      Long invocationId,
      Long parentThreadId,
      Long childThreadId,
      long sourceCommandSequence,
      Long terminalEntryId,
      Long finalAnswerEntryId,
      Long deliveryCommandSequence,
      Instant createdAt,
      Instant updatedAt) {
    return new ThreadJoin(
        invocationId,
        parentThreadId,
        childThreadId,
        sourceCommandSequence,
        terminalEntryId,
        finalAnswerEntryId,
        deliveryCommandSequence,
        createdAt,
        updatedAt,
        JoinDelivery.NOTIFY_PARENT,
        "Agent task",
        "call-1");
  }

  @Test
  void insertAndFindJoinRoundTripWithParent() {
    // 测试意图：验证携带 parentThreadId 的初始未匹配 ThreadJoin 可成功写入并完整读取全部字段。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    Long invocationId = TestIds.id(100);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    Optional<ThreadJoin> loaded = store.transaction(tx -> tx.joins().find(invocationId));
    assertTrue(loaded.isPresent());
    assertEquals(join, loaded.get());
    assertFalse(loaded.get().matched());
  }

  @Test
  void findJoinNonExistentReturnsEmpty() {
    // 测试意图：验证查找不存在的 invocationId 返回 Optional.empty()。
    Optional<ThreadJoin> loaded = store.transaction(tx -> tx.joins().find(TestIds.id(999)));
    assertTrue(loaded.isEmpty());
  }

  @Test
  void insertJoinRejectsSubMillisecondPrecision() {
    // 测试意图：验证 insertJoin 拒绝亚毫秒精度的 createdAt 与 updatedAt。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));

    ThreadJoin invalidCreatedAt =
        initialJoin(TestIds.id(102), baseline.threadId(), childId, 1L, T0.plusNanos(500), T1);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(invalidCreatedAt);
                }));

    ThreadJoin invalidUpdatedAt =
        initialJoin(TestIds.id(103), baseline.threadId(), childId, 1L, T0, T0.plusNanos(500));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(invalidUpdatedAt);
                }));
  }

  @Test
  void insertJoinRejectsAlreadyMatchedOrDeliveredJoin() {
    // 测试意图：验证 insertJoin 拒绝非初始（已 matched、已 delivered 或已 remind）的 Join。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));

    // 已冻结 terminal 结果的 Join
    ThreadJoin matched =
        joinReceipts(
            TestIds.id(104),
            baseline.threadId(),
            childId,
            1L,
            baseline.rootEntryId(),
            null,
            null,
            T0,
            T0);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(matched);
                }));

    // 已冻结结果并已完成父交付的 Join
    ThreadJoin delivered =
        joinReceipts(
            TestIds.id(105),
            baseline.threadId(),
            childId,
            1L,
            baseline.rootEntryId(),
            null,
            1L,
            T0,
            T0);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(delivered);
                }));
  }

  @Test
  void insertJoinRejectsDuplicateInvocationId() {
    // 测试意图：验证 insertJoin 拒绝重复的 invocationId 主键冲突。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    Long invocationId = TestIds.id(105);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(join);
                }));
  }

  @Test
  void insertJoinRejectsNonExistentChildThread() {
    // 测试意图：验证 insertJoin 在 childThreadId 对应线程不存在时抛出 IllegalArgumentException。
    Long nonExistentChildId = TestIds.id(888);
    ThreadJoin join = initialJoin(TestIds.id(106), baseline.threadId(), nonExistentChildId, 1L);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  tx.joins().insert(join);
                }));
  }

  @Test
  void insertJoinRejectsNonExistentParentThread() {
    // 测试意图：验证 insertJoin 在 parentThreadId 非空且对应父线程不存在时抛出 IllegalArgumentException。
    Long nonExistentParentId = TestIds.id(889);
    insertCommand(baseline.threadId(), 1L, TestIds.key(1));
    ThreadJoin join = initialJoin(TestIds.id(107), nonExistentParentId, baseline.threadId(), 1L);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  tx.joins().insert(join);
                }));
  }

  @Test
  void insertJoinRejectsNonExistentSourceCommand() {
    // 测试意图：验证 insertJoin 在子线程不存在对应 source_command_sequence 时抛出 IllegalArgumentException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    // 未在 childId 上插入 sequence 1 的 command
    ThreadJoin join = initialJoin(TestIds.id(108), baseline.threadId(), childId, 1L);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().insert(join);
                }));
  }

  @Test
  void insertJoinRejectsUnlockedChildThread() {
    // 测试意图：验证在未锁定子线程的情况下调用 insertJoin 抛出 IllegalStateException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    ThreadJoin join = initialJoin(TestIds.id(109), baseline.threadId(), childId, 1L);

    assertThrows(
        IllegalStateException.class, () -> inTransaction(store, tx -> tx.joins().insert(join)));
  }

  @Test
  void updateJoinRejectsUnlockedChildThread() {
    // 测试意图：验证在未锁定子线程的情况下调用 updateJoin 抛出 IllegalStateException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    Long invocationId = TestIds.id(110);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    assertThrows(
        IllegalStateException.class, () -> inTransaction(store, tx -> tx.joins().update(join)));
  }

  @Test
  void updateJoinRejectsNonExistentJoin() {
    // 测试意图：验证 updateJoin 在 join 不存在时抛出 IllegalArgumentException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    ThreadJoin join = initialJoin(TestIds.id(998), baseline.threadId(), childId, 1L);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(join);
                }));
  }

  @Test
  void updateJoinRejectsImmutableIdentityChanges() {
    // 测试意图：验证 updateJoin 拒绝篡改不可变持久身份字段（如 agent、sourceCommandSequence 等）。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(childId, 2L, TestIds.key(2));
    Long invocationId = TestIds.id(111);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    ThreadJoin alteredSourceCommandSequence =
        joinReceipts(invocationId, baseline.threadId(), childId, 2L, null, null, null, T0, T1);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(alteredSourceCommandSequence);
                }));
  }

  @Test
  void updateJoinMatchAndDeliveryRoundTrip() {
    // NOTIFY_PARENT 的冻结结果与交付序号必须在同一次持久更新中写入。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    Long invocationId = TestIds.id(113);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    // 产生子线程执行产生的终态 Entry（需在 open TURN_START 之内）
    Long turnStartId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id, baseline.sessionId(), baseline.rootEntryId(), childId, T1));
              return id;
            });
    Long terminalEntryId =
        insertChildEntry(store, baseline.sessionId(), turnStartId, userMessagePayload());
    Long finalAnswerEntryId =
        insertChildEntry(store, baseline.sessionId(), terminalEntryId, userMessagePayload());

    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    ThreadJoin delivered = join.match(terminalEntryId, finalAnswerEntryId, T1).delivered(1L, T2);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().update(delivered);
        });

    ThreadJoin storedDelivered =
        store.transaction(tx -> tx.joins().find(invocationId).orElseThrow());
    assertEquals(delivered, storedDelivered);
    assertTrue(storedDelivered.matched());
    assertEquals(terminalEntryId, storedDelivered.terminalEntryId());
    assertEquals(finalAnswerEntryId, storedDelivered.finalAnswerEntryId());
    assertEquals(1L, storedDelivered.deliveryCommandSequence());
  }

  @Test
  void updateJoinRejectsFrozenTerminalAndFinalAnswerChanges() {
    // 测试意图：验证 matched 后 terminalEntryId 与 finalAnswerEntryId 均被冻结，不得再改写。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    Long invocationId = TestIds.id(117);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    Baseline other = seedThreadBaseline(store);
    ThreadJoin delivered =
        join.match(baseline.rootEntryId(), baseline.rootEntryId(), T1).delivered(1L, T1);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().update(delivered);
        });

    // 改写 terminalEntryId
    ThreadJoin changedTerminal =
        joinReceipts(
            invocationId,
            baseline.threadId(),
            childId,
            1L,
            other.rootEntryId(),
            baseline.rootEntryId(),
            1L,
            T0,
            T2);
    assertJoinRejected(
        "join durable identity or receipt cannot change",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(changedTerminal);
                }));

    // 改写 finalAnswerEntryId
    ThreadJoin changedFinalAnswer =
        joinReceipts(
            invocationId,
            baseline.threadId(),
            childId,
            1L,
            baseline.rootEntryId(),
            other.rootEntryId(),
            1L,
            T0,
            T2);
    assertJoinRejected(
        "join durable identity or receipt cannot change",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(changedFinalAnswer);
                }));
  }

  @Test
  void updateJoinRejectsDeliveryCommandSequenceChange() {
    // 测试意图：验证已写入的 deliveryCommandSequence 不可更改。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    insertCommand(baseline.threadId(), 2L, TestIds.key(3));
    Long invocationId = TestIds.id(118);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    ThreadJoin delivered = join.match(baseline.rootEntryId(), null, T1).delivered(1L, T2);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().update(delivered);
        });

    ThreadJoin changedDelivery =
        joinReceipts(
            invocationId,
            baseline.threadId(),
            childId,
            1L,
            baseline.rootEntryId(),
            null,
            2L,
            T0,
            T3);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(changedDelivery);
                }));
  }

  @Test
  void joinRequiresFinalAnswerEntryToImplyTerminalEntry() {
    // 测试意图：验证 ThreadJoin 构造时 finalAnswerEntryId 必须依附 terminalEntryId。
    assertThrows(
        IllegalArgumentException.class,
        () ->
            joinReceipts(
                TestIds.id(880),
                TestIds.id(881),
                TestIds.id(882),
                1L,
                null,
                TestIds.id(883),
                null,
                T0,
                T0));
  }

  @Test
  void updateJoinMatchRejectsNonExistentTerminalEntry() {
    // 测试意图：验证 updateJoin 匹配时若 terminalEntryId 或 finalAnswerEntryId 对应 Entry 不存在
    // 则抛出 IllegalArgumentException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    Long invocationId = TestIds.id(114);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    Long nonExistentEntryId = TestIds.id(987);
    ThreadJoin matchedNonExistentTerminal =
        join.match(nonExistentEntryId, null, T1).delivered(1L, T1);
    assertJoinRejected(
        "entry " + nonExistentEntryId + " does not exist",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(matchedNonExistentTerminal);
                }));

    ThreadJoin matchedNonExistentFinalAnswer =
        join.match(baseline.rootEntryId(), nonExistentEntryId, T1).delivered(1L, T1);
    assertJoinRejected(
        "entry " + nonExistentEntryId + " does not exist",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(matchedNonExistentFinalAnswer);
                }));
  }

  @Test
  void updateJoinDeliveryRejectsNonExistentDeliveryCommand() {
    // 测试意图：验证 updateJoin 交付时若父线程不存在指定 delivery command sequence 则抛出 IllegalArgumentException。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    Long invocationId = TestIds.id(115);
    ThreadJoin join = initialJoin(invocationId, baseline.threadId(), childId, 1L);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join);
        });

    ThreadJoin delivered = join.match(baseline.rootEntryId(), null, T1).delivered(1L, T2);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(delivered);
                }));

    // 只补齐缺失的父命令后，同一更新必须成功，排除其它前置校验导致的假阳性。
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().update(delivered);
        });
    assertEquals(delivered, store.transaction(tx -> tx.joins().find(invocationId).orElseThrow()));
  }

  @Test
  void loadIncompleteJoinsFiltersByChildAndUnfrozenTerminalAndSortsCorrectly() {
    // 测试意图：验证 loadIncompleteJoins 只返回指定子线程且尚未冻结 terminal（terminalEntryId 为 null）的 join，
    // 按 (createdAt, invocationId) 升序；已 matched 的 join 与其它子线程的 join 均被排除。
    Long childId1 =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    Long childId2 =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId1, 1L, TestIds.key(1));
    insertCommand(childId1, 2L, TestIds.key(2));
    insertCommand(childId1, 3L, TestIds.key(3));
    insertCommand(childId1, 4L, TestIds.key(4));
    insertCommand(childId2, 1L, TestIds.key(5));

    Long id1 = TestIds.id(201);
    Long id2 = TestIds.id(202);
    Long id3 = TestIds.id(203);
    Long id4 = TestIds.id(204);
    Long id5 = TestIds.id(205);

    ThreadJoin join1 = initialJoin(id1, baseline.threadId(), childId1, 1L, T1, T1);
    ThreadJoin join2 = initialJoin(id2, baseline.threadId(), childId1, 2L, T0, T0);
    ThreadJoin join3 = initialJoin(id3, baseline.threadId(), childId1, 3L, T2, T2);
    // 与 join3 同时创建，用于验证 invocationId 升序的稳定次序
    ThreadJoin join4 = initialJoin(id5, baseline.threadId(), childId1, 4L, T2, T2);
    ThreadJoin joinOtherChild = initialJoin(id4, baseline.threadId(), childId2, 1L, T0, T0);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId1);
          tx.joins().insert(join1);
          tx.joins().insert(join2);
          tx.joins().insert(join3);
          tx.joins().insert(join4);
          tx.threads().lock(childId2);
          tx.joins().insert(joinOtherChild);
        });

    assertEquals(
        List.of(join2, joinOtherChild, join1, join3, join4),
        store.transaction(tx -> tx.joins().loadIncompleteChildren(baseline.threadId())));
    assertTrue(store.transaction(tx -> tx.joins().loadIncompleteChildren(childId1)).isEmpty());

    // joinOtherChild 属于不同 child，不参与 childId1 的 incomplete 集合
    assertEquals(
        List.of(join2, join1, join3, join4),
        store.transaction(tx -> tx.joins().loadIncomplete(childId1)));
    assertTrue(store.transaction(tx -> tx.joins().loadIncomplete(TestIds.id(999))).isEmpty());

    insertCommand(baseline.threadId(), 1L, TestIds.key(6));
    ThreadJoin deliveredJoin1 = join1.match(baseline.rootEntryId(), null, T3).delivered(1L, T3);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId1);
          tx.joins().update(deliveredJoin1);
        });

    assertEquals(
        List.of(join2, join3, join4), store.transaction(tx -> tx.joins().loadIncomplete(childId1)));
    assertEquals(
        List.of(join2, joinOtherChild, join3, join4),
        store.transaction(tx -> tx.joins().loadIncompleteChildren(baseline.threadId())));
  }

  @Test
  void matchedNotifyParentRequiresDeliveryCommandSequence() {
    // 测试意图：验证 NOTIFY_PARENT Join 严禁中间 matched-but-undelivered 状态持久化；
    // 冻结结果必须与 deliveryCommandSequence 原子落库，单独 match 更新抛出异常。
    Long parentId = baseline.threadId();
    Long childId = createChildThread(parentId, baseline.sessionId(), baseline.rootEntryId());

    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(parentId, 1L, TestIds.key(2));

    Long id1 = TestIds.id(301);
    ThreadJoin join1 = initialJoin(id1, parentId, childId, 1L, T0, T0);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(join1);
        });

    ThreadJoin matchedWithoutDelivery = join1.match(baseline.rootEntryId(), null, T2);
    assertJoinRejected(
        "a matched NOTIFY_PARENT join requires a delivery command sequence",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins().update(matchedWithoutDelivery);
                }));

    ThreadJoin delivered = matchedWithoutDelivery.delivered(1L, T3);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().update(delivered);
        });

    ThreadJoin found = store.transaction(tx -> tx.joins().find(id1)).orElseThrow();
    assertEquals(delivered, found);
  }

  @Test
  void duplicateStopReceiptInBatchLeavesNoRows() {
    Long thread = baseline.threadId();
    UUID request = UUID.randomUUID();
    var receipt =
        new StoppedThreadReceipt(
            thread, request, null, 0, List.of(), JobCancelReason.USER, null, null);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.stops().insertReceipts(thread, request, List.of(receipt, receipt)));
        });
    assertTrue(store.transaction(tx -> tx.stops().findReceipt(thread, request)).isEmpty());
    assertTrue(store.transaction(tx -> tx.stops().loadByRootRequest(thread, request)).isEmpty());
  }

  private Long seedJob(StoreTestSupport.TurnBaseline turn, boolean scheduled) {
    return store.transaction(
        tx -> {
          tx.threads().lock(turn.threadId()).orElseThrow();
          Instant now = tx.now();
          var job =
              new ShellJob(
                  tx.nextId(),
                  turn.threadId(),
                  turn.turnStartEntryId(),
                  ENV_1,
                  "call-1",
                  "Build",
                  "{}",
                  ShellJobStatus.READY,
                  null,
                  null,
                  null,
                  now,
                  now,
                  null,
                  null,
                  now.plusSeconds(60));
          assertEquals(
              ShellJobLimits.Admission.ACCEPTED,
              scheduled ? StoreTestSupport.registerShellJob(tx, job) : tx.shellJobs().insert(job));
          return job.id();
        });
  }

  private void finishJob(Long thread, Long id) {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          var running = tx.shellJobs().lockForUpdate(id).orElseThrow().start(tx.now());
          tx.shellJobs().update(running);
          tx.shellJobs().update(running.finish(ShellJobStatus.SUCCEEDED, "{}", tx.now()));
        });
  }

  private int deleteThread(Long thread) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(thread);
          tx.threads().lock(thread).orElseThrow();
          return tx.threads().delete(List.of(thread), new DriverRegistry());
        });
  }

  @Test
  void unfinishedJobAloneBlocksDeletion() {
    var turn = StoreTestSupport.seedTurnBaseline(store);
    Long id = seedJob(turn, false);
    assertTrue(
        store.transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, id))).isEmpty());
    assertThrows(IllegalStateException.class, () -> deleteThread(turn.threadId()));
    assertTrue(store.transaction(tx -> tx.shellJobs().find(id)).isPresent());
    assertTrue(store.transaction(tx -> tx.threads().find(turn.threadId())).isPresent());
  }

  @Test
  void activeJobWorkBlocksTerminalJobDeletion() {
    var turn = StoreTestSupport.seedTurnBaseline(store);
    Long id = seedJob(turn, true);
    finishJob(turn.threadId(), id);
    assertThrows(IllegalStateException.class, () -> deleteThread(turn.threadId()));
    assertTrue(
        store
            .transaction(tx -> tx.work().find(new WorkTarget(WorkTargetType.JOB, id)))
            .isPresent());
    assertTrue(store.transaction(tx -> tx.shellJobs().find(id)).isPresent());
    assertTrue(store.transaction(tx -> tx.threads().find(turn.threadId())).isPresent());
  }

  @Test
  void deepDeletionClearsJobWaitAndReceipts() {
    var turn = StoreTestSupport.seedTurnBaseline(store);
    Long thread = turn.threadId();
    Long id = seedJob(turn, true);
    finishJob(thread, id);
    var job = new WorkTarget(WorkTargetType.JOB, id);
    var wait = new WorkTarget(WorkTargetType.JOB_WAIT, thread);
    UUID request = UUID.randomUUID();
    var receipt =
        new StoppedThreadReceipt(
            thread, request, null, 0, List.of(), JobCancelReason.USER, null, null);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          tx.work().lock(job).orElseThrow();
          assertTrue(tx.work().delete(job));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(thread).orElseThrow();
          tx.stops().insertReceipts(thread, request, List.of(receipt));
          tx.work().putJobWait(thread, new JobWait(turn.turnStartEntryId(), tx.nextId(), tx.now()));
          tx.work().request(wait);
        });
    assertTrue(store.transaction(tx -> tx.work().find(wait)).isPresent());
    assertTrue(store.transaction(tx -> tx.work().findJobWait(thread)).isPresent());
    assertEquals(
        List.of(receipt), store.transaction(tx -> tx.stops().loadByRootRequest(thread, request)));
    assertEquals(1, deleteThread(thread));
    assertTrue(store.transaction(tx -> tx.shellJobs().find(id)).isEmpty());
    assertTrue(store.transaction(tx -> tx.work().find(job)).isEmpty());
    assertTrue(store.transaction(tx -> tx.work().find(wait)).isEmpty());
    assertTrue(store.transaction(tx -> tx.work().findJobWait(thread)).isEmpty());
    assertTrue(store.transaction(tx -> tx.stops().findReceipt(thread, request)).isEmpty());
    assertTrue(store.transaction(tx -> tx.stops().loadByRootRequest(thread, request)).isEmpty());
  }

  @Test
  void emptyJoinDeletionLeavesPendingJoinIntact() {
    Long child =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(child, 1L, TestIds.key(1));
    Long id = TestIds.id(501);
    insertJoin(child, id, 1L);
    inTransaction(
        store,
        tx -> {
          var before = tx.joins().find(id).orElseThrow();
          assertEquals(0, tx.joins().deleteForThreads(List.of()));
          assertEquals(before, tx.joins().find(id).orElseThrow());
        });
  }

  @Test
  void rejectedJoinDeletionKeepsFirstDelivered() {
    assertRejectedJoinDeletion(TestIds.id(501));
  }

  @Test
  void rejectedJoinDeletionKeepsSecondDelivered() {
    assertRejectedJoinDeletion(TestIds.id(502));
  }

  private void assertRejectedJoinDeletion(Long delivered) {
    insertCommand(baseline.threadId(), 1L, TestIds.key(1));
    Long a = createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    Long b = createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(a, 1L, TestIds.key(2));
    insertCommand(b, 1L, TestIds.key(3));
    Long first = TestIds.id(501);
    Long second = TestIds.id(502);
    insertJoin(a, first, 1L);
    insertJoin(b, second, 1L);
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(a).orElseThrow();
          tx.threads().lock(b).orElseThrow();
          var join = tx.joins().find(delivered).orElseThrow();
          tx.joins().update(join.match(baseline.rootEntryId(), null, T1).delivered(1L, T2));
          assertThrows(
              IllegalArgumentException.class, () -> tx.joins().deleteForThreads(List.of(a, b)));
        });
    assertTrue(store.transaction(tx -> tx.joins().find(first)).isPresent());
    assertTrue(store.transaction(tx -> tx.joins().find(second)).isPresent());
  }

  @Test
  void deleteThreadsRejectsDeletionWhenReferencedByJoins() {
    // 测试意图：验证 deleteThreads 在线程存在关联 join 时拒绝删除，显式清理 join 后方可 GC 线程。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(2));
    Long invocationId = TestIds.id(501);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins().insert(initialJoin(invocationId, baseline.threadId(), childId, 1L));
        });

    // 直接尝试 deleteThreads 删除 childId 抛异常
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(childId);
                  tx.threads().delete(List.of(childId), new DriverRegistry());
                }));

    // 直接尝试 deleteThreads 删除 parent 线程也抛异常
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(baseline.threadId());
                  tx.threads().delete(List.of(baseline.threadId()), new DriverRegistry());
                }));

    // 匹配并交付 Join
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          ThreadJoin join = tx.joins().find(invocationId).orElseThrow();
          tx.joins().update(join.match(baseline.rootEntryId(), null, T1).delivered(1L, T2));
        });

    // 交付后但尚未清理 Join 时，deleteThreads 仍应被拒绝
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(childId);
                  tx.threads().delete(List.of(childId), new DriverRegistry());
                }));

    // 显式清理 Join 后，deleteThreads 成功删除 childId，父线程保留
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(childId);
          tx.joins().deleteForThreads(List.of(childId));
          tx.threads().delete(List.of(childId), new DriverRegistry());
        });

    assertTrue(store.transaction(tx -> tx.threads().find(childId)).isEmpty());
    assertTrue(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
  }

  @Test
  void deleteThreadsRejectsParentWhenSurvivingChildExists() {
    // 测试意图：验证 deleteThreads 在父线程存在存活子线程时拒绝删除，避免底层外键异常并保证清理顺序。
    Long rootId = baseline.threadId();
    Long childId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());

    // 尝试单独删除 parent 线程抛出异常
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(rootId);
                  tx.threads().lock(rootId);
                  tx.threads().delete(List.of(rootId), new DriverRegistry());
                }));

    assertTrue(store.transaction(tx -> tx.threads().find(rootId)).isPresent());
    assertTrue(store.transaction(tx -> tx.threads().find(childId)).isPresent());

    // 先删除子线程，再删除父线程均成功
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(rootId);
          tx.threads().lock(childId);
          tx.threads().delete(List.of(childId), new DriverRegistry());
        });
    assertTrue(store.transaction(tx -> tx.threads().find(childId)).isEmpty());
    assertTrue(store.transaction(tx -> tx.threads().find(rootId)).isPresent());

    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(rootId);
          tx.threads().lock(rootId);
          tx.threads().delete(List.of(rootId), new DriverRegistry());
        });
    assertTrue(store.transaction(tx -> tx.threads().find(rootId)).isEmpty());
  }

  @Test
  void executionIdentityIsImmutableAndDuplicateAcknowledgementIsIdempotent() {
    // 测试意图：执行代次身份登记后不可替换；重复 ACK 保持首次证据，旧代次不能确认新代次。
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(810);
    ExecutionExitFact first =
        fact(
            TestIds.id(811),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact remote =
        fact(
            TestIds.id(812),
            threadId,
            invocationId,
            1,
            first.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            first.executionId());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          assertEquals(first, tx.exits().register(first));
          assertEquals(first, tx.exits().register(first));
          assertEquals(remote, tx.exits().register(remote));
          return null;
        });
    ExecutionExitFact replacedLease =
        fact(
            first.executionId(),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    IllegalArgumentException replacedIdentity =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits().register(replacedLease);
                    }));
    assertEquals(
        "execution " + first.executionId() + " identity cannot be replaced",
        replacedIdentity.getMessage());
    ExecutionExitFact acknowledged =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              ExecutionExitFact confirmed =
                  tx.exits().confirm(first, ExecutionExitState.STUDIO_EXITED, T0).orElseThrow();
              ExecutionExitFact repeated =
                  tx.exits().confirm(first, ExecutionExitState.STUDIO_EXITED, T0).orElseThrow();
              assertEquals(confirmed, repeated);
              assertEquals(ExecutionExitState.STUDIO_EXITED, repeated.state());
              return repeated;
            });
    IllegalArgumentException downgradedExit =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits().confirm(first, ExecutionExitState.NOT_STARTED, T0);
                    }));
    assertEquals(
        "execution " + first.executionId() + " is already confirmed as STUDIO_EXITED",
        downgradedExit.getMessage());
    assertEquals(ExecutionExitState.STUDIO_EXITED, acknowledged.state());
    IllegalArgumentException staleConfirmation =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits()
                          .confirm(replacedLease, ExecutionExitState.STUDIO_EXITED, T0);
                    }));
    assertEquals(
        "execution " + first.executionId() + " identity cannot be replaced",
        staleConfirmation.getMessage());
    assertEquals(
        ExecutionExitState.STUDIO_EXITED,
        store.transaction(tx -> tx.exits().find(first.executionId()).orElseThrow().state()));
    assertEquals(
        List.of(remote.executionId()),
        store.transaction(
            tx ->
                tx.exits().loadUnconfirmed(threadId).stream()
                    .map(ExecutionExitFact::executionId)
                    .toList()));
  }

  @Test
  void abandonmentIsStaleReplayableAndUpgradeableByRealEvidence() {
    // 测试意图：ABANDONED 不是退出确认，不进入未确认列表；重复放弃幂等，真实证据可升级并保留 abandonedAt。
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(820);
    ExecutionExitFact exitFact =
        fact(
            TestIds.id(821),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(exitFact);
          return null;
        });

    ExecutionExitFact abandoned =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              ExecutionExitFact changed = tx.exits().abandon(exitFact, T0).orElseThrow();
              ExecutionExitFact repeated =
                  tx.exits().abandon(exitFact, T0.plusMillis(500)).orElseThrow();
              assertEquals(changed, repeated);
              return changed;
            });
    assertEquals(ExecutionExitState.ABANDONED, abandoned.state());
    assertNull(abandoned.confirmedAt());
    assertEquals(T0, abandoned.abandonedAt());
    assertTrue(
        store.transaction(tx -> tx.exits().loadUnconfirmed(threadId)).stream()
            .noneMatch(candidate -> candidate.executionId().equals(exitFact.executionId())));

    ExecutionExitFact confirmed =
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              return tx.exits()
                  .confirm(exitFact, ExecutionExitState.STUDIO_EXITED, T0.plusMillis(1))
                  .orElseThrow();
            });
    assertEquals(ExecutionExitState.STUDIO_EXITED, confirmed.state());
    assertEquals(T0.plusMillis(1), confirmed.confirmedAt());
    assertEquals(T0, confirmed.abandonedAt());
    assertEquals(
        confirmed,
        store.transaction(
            tx -> {
              tx.threads().lock(threadId);
              return tx.exits()
                  .confirm(exitFact, ExecutionExitState.STUDIO_EXITED, T0.plusMillis(2))
                  .orElseThrow();
            }));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            store.transaction(
                tx -> {
                  tx.threads().lock(threadId);
                  return tx.exits().abandon(exitFact, T0.plusMillis(3));
                }));
  }

  @Test
  void executionKindStateCombinationsAndRemoteParentIdentityAreConstrained() {
    // 测试意图：退出证据必须与 kind 匹配；Remote 只能挂同代 TOOL 或 DRIVER 父，非法登记/ACK 都不写。
    Long threadId = baseline.threadId();
    ExecutionExitFact tool =
        fact(
            TestIds.id(830),
            threadId,
            TestIds.id(831),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact model =
        fact(
            TestIds.id(832),
            threadId,
            TestIds.id(833),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.DRIVER,
            null);
    ExecutionExitFact remote =
        fact(
            TestIds.id(834),
            threadId,
            TestIds.id(831),
            1,
            tool.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            tool.executionId());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(tool);
          tx.exits().register(model);
          tx.exits().register(remote);
          return null;
        });
    IllegalArgumentException modelRemoteAck =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits().confirm(model, ExecutionExitState.REMOTE_ACKNOWLEDGED, T0);
                    }));
    assertLocalExecutionRejectsRemoteAcknowledgement(modelRemoteAck);
    assertEquals(
        ExecutionExitState.STUDIO_EXITED,
        store
            .transaction(
                tx -> {
                  tx.threads().lock(threadId);
                  return tx.exits().confirm(model, ExecutionExitState.STUDIO_EXITED, T0);
                })
            .orElseThrow()
            .state());
    assertEquals(
        ExecutionExitState.REMOTE_ACKNOWLEDGED,
        store
            .transaction(
                tx -> {
                  tx.threads().lock(threadId);
                  return tx.exits().confirm(remote, ExecutionExitState.REMOTE_ACKNOWLEDGED, T0);
                })
            .orElseThrow()
            .state());

    // 已登记的 REMOTE 不能成为另一个 REMOTE 的父代。
    ExecutionExitFact wrongKindParent = remote;
    ExecutionExitFact wrongKindRemote =
        fact(
            TestIds.id(837),
            threadId,
            TestIds.id(831),
            1,
            wrongKindParent.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            wrongKindParent.executionId());
    ExecutionExitFact otherLeaseParent =
        fact(
            TestIds.id(838),
            threadId,
            TestIds.id(839),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact wrongIdentityRemote =
        fact(
            TestIds.id(840),
            threadId,
            TestIds.id(839),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.REMOTE,
            otherLeaseParent.executionId());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(otherLeaseParent);
          return null;
        });
    IllegalArgumentException wrongKindParentFailure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits().register(wrongKindRemote);
                    }));
    assertEquals(
        "remote execution parent must be the same generation's TOOL, DRIVER or LOCAL_EXECUTION execution",
        wrongKindParentFailure.getMessage());
    IllegalArgumentException wrongLeaseParentFailure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits().register(wrongIdentityRemote);
                    }));
    assertEquals(
        "remote execution parent must be the same generation's TOOL, DRIVER or LOCAL_EXECUTION execution",
        wrongLeaseParentFailure.getMessage());
    assertTrue(store.transaction(tx -> tx.exits().find(wrongKindRemote.executionId())).isEmpty());
    assertTrue(
        store.transaction(tx -> tx.exits().find(wrongIdentityRemote.executionId())).isEmpty());

    // 验证 DRIVER execution 作为 parent 注册 REMOTE execution 成功
    ExecutionExitFact agentParent =
        fact(
            TestIds.id(841),
            threadId,
            TestIds.id(842),
            1,
            AGENT_LEASE,
            ExecutionExitKind.DRIVER,
            null);
    ExecutionExitFact agentRemote =
        fact(
            TestIds.id(843),
            threadId,
            TestIds.id(842),
            1,
            AGENT_LEASE,
            ExecutionExitKind.REMOTE,
            agentParent.executionId());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(agentParent);
          tx.exits().register(agentRemote);
          return null;
        });
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store
            .transaction(
                tx -> {
                  tx.threads().lock(threadId);
                  return tx.exits().find(agentRemote.executionId());
                })
            .orElseThrow()
            .state());
  }

  @Test
  void overlappingLeaseGenerationsConfirmIndependently() {
    // 测试意图：同 invocation 的旧新代以不同 lease 并存，确认其中一代不改变另一代的未确认事实。
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(850);
    ExecutionExitFact oldGeneration =
        fact(
            TestIds.id(851),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.DRIVER,
            null);
    ExecutionExitFact newGeneration =
        fact(
            TestIds.id(852),
            threadId,
            invocationId,
            2,
            UUID.randomUUID(),
            ExecutionExitKind.DRIVER,
            null);
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(oldGeneration);
          tx.exits().register(newGeneration);
          return null;
        });

    ExecutionExitFact confirmed =
        store
            .transaction(
                tx -> {
                  tx.threads().lock(threadId);
                  return tx.exits().confirm(newGeneration, ExecutionExitState.STUDIO_EXITED, T0);
                })
            .orElseThrow();
    assertEquals(ExecutionExitState.STUDIO_EXITED, confirmed.state());
    assertEquals(
        List.of(oldGeneration.executionId()),
        store.transaction(
            tx ->
                tx.exits().loadUnconfirmed(threadId).stream()
                    .map(ExecutionExitFact::executionId)
                    .toList()));
    IllegalArgumentException oldGenerationRemoteAck =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      tx.threads().lock(threadId);
                      return tx.exits()
                          .confirm(oldGeneration, ExecutionExitState.REMOTE_ACKNOWLEDGED, T0);
                    }));
    assertLocalExecutionRejectsRemoteAcknowledgement(oldGenerationRemoteAck);
    assertEquals(
        ExecutionExitState.UNCONFIRMED,
        store.transaction(
            tx -> tx.exits().find(oldGeneration.executionId()).orElseThrow().state()));
  }

  @Test
  void deleteThreadsRemovesExecutionFactsWithoutCallingThatExit() {
    // 测试意图：Thread 深删清理本地代次及其远端子事实，且删除不是退出确认。
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(820);
    ExecutionExitFact local =
        fact(
            TestIds.id(821),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact remote =
        fact(
            TestIds.id(822),
            threadId,
            invocationId,
            1,
            local.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            local.executionId());
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(local);
          tx.exits().register(remote);
          return null;
        });
    store.transaction(
        tx -> {
          tx.threads().lockTree(threadId);
          tx.threads().lock(threadId);
          assertEquals(1, tx.threads().delete(List.of(threadId), new DriverRegistry()));
          return null;
        });
    assertTrue(store.transaction(tx -> tx.exits().find(local.executionId())).isEmpty());
    assertTrue(store.transaction(tx -> tx.exits().find(remote.executionId())).isEmpty());
    assertTrue(store.transaction(tx -> tx.threads().find(threadId)).isEmpty());
  }

  /** kind/state 配对属于应用层不变量；数据库只校验枚举，负例必须在写库前被拒绝。 */
  private static void assertLocalExecutionRejectsRemoteAcknowledgement(
      IllegalArgumentException failure) {
    assertEquals("only a remote execution can be remote-acknowledged", failure.getMessage());
  }

  private static final UUID AGENT_LEASE = UUID.randomUUID();
  private static final EnvironmentId ENV_1 = EnvironmentId.of(TestIds.id(901));
  private static final EnvironmentId ENV_2 = EnvironmentId.of(TestIds.id(902));

  private static ExecutionExitFact fact(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID lease,
      ExecutionExitKind kind,
      Long parentExecutionId) {
    return fact(
        executionId,
        threadId,
        invocationId,
        attempt,
        lease,
        kind,
        parentExecutionId,
        kind == ExecutionExitKind.REMOTE ? ENV_1 : null,
        T0);
  }

  private static ExecutionExitFact fact(
      Long executionId,
      Long threadId,
      Long invocationId,
      int attempt,
      UUID lease,
      ExecutionExitKind kind,
      Long parentExecutionId,
      EnvironmentId environmentId,
      Instant registeredAt) {
    return ExecutionExitFixtures.fact(
        executionId,
        threadId,
        invocationId,
        attempt,
        lease,
        kind,
        parentExecutionId,
        environmentId,
        ExecutionExitState.UNCONFIRMED,
        registeredAt,
        null,
        null);
  }

  /**
   * 测试意图：loadUnconfirmedRemote 严格按 EnvironmentId 过滤未确认的 REMOTE 事实， 排除已确认事实与其它环境的事实，并按 (created_at,
   * execution_id) 升序排序。
   */
  @Test
  void loadUnconfirmedRemoteFiltersByEnvironmentAndStateAndSortsChronologically() {
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(830);
    ExecutionExitFact parent =
        fact(
            TestIds.id(831),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact remoteEnv1Early =
        fact(
            TestIds.id(832),
            threadId,
            invocationId,
            1,
            parent.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parent.executionId(),
            ENV_1,
            T0);
    ExecutionExitFact remoteEnv1Late =
        fact(
            TestIds.id(833),
            threadId,
            invocationId,
            1,
            parent.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parent.executionId(),
            ENV_1,
            T0.plusMillis(10));
    ExecutionExitFact remoteEnv2 =
        fact(
            TestIds.id(834),
            threadId,
            invocationId,
            1,
            parent.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parent.executionId(),
            ENV_2,
            T0);

    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(parent);
          tx.exits().register(remoteEnv1Late);
          tx.exits().register(remoteEnv1Early);
          tx.exits().register(remoteEnv2);
          return null;
        });

    // 此时 ENV_1 下应有两条未确认远端事实，并按时间升序排列
    List<ExecutionExitFact> env1Facts =
        store.transaction(tx -> tx.exits().loadUnconfirmedRemote(ENV_1));
    assertEquals(List.of(remoteEnv1Early, remoteEnv1Late), env1Facts);

    // 确认一条后，loadUnconfirmedRemote 不返回该事实
    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits()
              .confirm(remoteEnv1Early, ExecutionExitState.REMOTE_ACKNOWLEDGED, T0.plusMillis(20))
              .orElseThrow();
          return null;
        });

    List<ExecutionExitFact> env1Remaining =
        store.transaction(tx -> tx.exits().loadUnconfirmedRemote(ENV_1));
    assertEquals(List.of(remoteEnv1Late), env1Remaining);

    // ENV_2 仅有一条
    List<ExecutionExitFact> env2Facts =
        store.transaction(tx -> tx.exits().loadUnconfirmedRemote(ENV_2));
    assertEquals(List.of(remoteEnv2), env2Facts);
  }

  /**
   * 测试意图：loadRemote 按 invocationId 与 attempt 读取全部 REMOTE 事实， 精确覆盖 0 条（未登记）、1 条（恰好一条）、多条（同一 attempt
   * 多条）三种情况，并按时间与 executionId 排序。
   */
  @Test
  void loadRemoteCoversZeroOneAndMultipleFactsWithSorting() {
    Long threadId = baseline.threadId();
    Long invocationId = TestIds.id(840);
    Long otherInvocationId = TestIds.id(841);

    // 1. 0 条事实场景
    List<ExecutionExitFact> zeroFacts =
        store.transaction(tx -> tx.exits().loadRemote(invocationId, 1));
    assertTrue(zeroFacts.isEmpty(), "未登记时应返回空列表");

    ExecutionExitFact parentAttempt1 =
        fact(
            TestIds.id(842),
            threadId,
            invocationId,
            1,
            UUID.randomUUID(),
            ExecutionExitKind.TOOL,
            null);
    ExecutionExitFact remote1 =
        fact(
            TestIds.id(843),
            threadId,
            invocationId,
            1,
            parentAttempt1.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parentAttempt1.executionId(),
            ENV_1,
            T0.plusMillis(5));

    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(parentAttempt1);
          tx.exits().register(remote1);
          return null;
        });

    // 2. 恰有 1 条事实场景
    List<ExecutionExitFact> oneFact =
        store.transaction(tx -> tx.exits().loadRemote(invocationId, 1));
    assertEquals(1, oneFact.size());
    assertEquals(remote1, oneFact.getFirst());

    // 其它 attempt 仍为 0 条
    assertTrue(store.transaction(tx -> tx.exits().loadRemote(invocationId, 2)).isEmpty());
    // 其它 invocationId 仍为 0 条
    assertTrue(store.transaction(tx -> tx.exits().loadRemote(otherInvocationId, 1)).isEmpty());

    // 3. 多条事实场景（同一 invocation 与 attempt 下登记第二条远端调用）
    ExecutionExitFact remote2 =
        fact(
            TestIds.id(844),
            threadId,
            invocationId,
            1,
            parentAttempt1.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parentAttempt1.executionId(),
            ENV_1,
            T0);
    ExecutionExitFact remote3 =
        fact(
            TestIds.id(845),
            threadId,
            invocationId,
            1,
            parentAttempt1.ownerLeaseToken(),
            ExecutionExitKind.REMOTE,
            parentAttempt1.executionId(),
            ENV_1,
            T0);

    store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          tx.exits().register(remote3);
          tx.exits().register(remote2);
          return null;
        });

    List<ExecutionExitFact> multipleFacts =
        store.transaction(tx -> tx.exits().loadRemote(invocationId, 1));
    assertEquals(List.of(remote2, remote3, remote1), multipleFacts);
  }

  @Test
  void deleteThreadsSucceedsDeletingHierarchyInSingleBatch() {
    // 测试意图：验证 deleteThreads 在单个批次中同时删除多级父子线程时，内部按子到父的规范拓扑顺序清理。
    Long rootId = baseline.threadId();
    Long childId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long grandChildId = createChildThread(childId, baseline.sessionId(), baseline.rootEntryId());

    insertCommand(rootId, 1L, TestIds.key(1));
    insertCommand(childId, 1L, TestIds.key(2));
    insertCommand(grandChildId, 1L, TestIds.key(3));

    List<Long> allHierarchyThreads =
        List.of(rootId, childId, grandChildId).stream().sorted().toList();

    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(rootId);
              for (Long threadId : allHierarchyThreads) {
                tx.threads().lock(threadId);
              }
              return tx.threads()
                  .delete(List.of(rootId, childId, grandChildId), new DriverRegistry());
            });
    assertEquals(3, deleted);

    store.transaction(
        tx -> {
          assertTrue(tx.threads().find(rootId).isEmpty());
          assertTrue(tx.threads().find(childId).isEmpty());
          assertTrue(tx.threads().find(grandChildId).isEmpty());
          return null;
        });
  }

  @Test
  void fullCleanupValidDeliveredChildWithParentAndMultiSessionMultiTree() {
    // 测试意图：验证完整深清理流程（joins -> child threads -> parent -> entries -> sessions）
    // 在包含交付子线程及多 Session 多树环境下的正确性与隔离性，确保目标 Session 完全清理且非目标 Session 完整保留。
    Long sessionA = baseline.sessionId();
    Long rootA = baseline.threadId();
    Long childA1 = createChildThread(rootA, sessionA, baseline.rootEntryId());
    Long childA2 = createChildThread(rootA, sessionA, baseline.rootEntryId());
    insertCommand(childA1, 1L, TestIds.key(1));
    insertCommand(childA2, 1L, TestIds.key(2));
    insertCommand(rootA, 1L, TestIds.key(3));
    insertCommand(rootA, 2L, TestIds.key(4));

    Long joinA1 = TestIds.id(601);
    Long joinA2 = TestIds.id(602);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childA1);
          ThreadJoin j1 = initialJoin(joinA1, rootA, childA1, 1L);
          tx.joins().insert(j1);
          tx.joins().update(j1.match(baseline.rootEntryId(), null, T1).delivered(1L, T2));

          tx.threads().lock(childA2);
          ThreadJoin j2 = initialJoin(joinA2, rootA, childA2, 1L);
          tx.joins().insert(j2);
          tx.joins().update(j2.match(baseline.rootEntryId(), null, T1).delivered(2L, T2));
        });

    // 建立隔离的 Session B 及关联事实
    Baseline baselineB = seedThreadBaseline(store);
    Long sessionB = baselineB.sessionId();
    Long rootB = baselineB.threadId();
    Long childB = createChildThread(rootB, sessionB, baselineB.rootEntryId());
    insertCommand(childB, 1L, TestIds.key(5));
    insertCommand(rootB, 1L, TestIds.key(6));
    Long joinB = TestIds.id(603);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childB);
          ThreadJoin jb = initialJoin(joinB, rootB, childB, 1L);
          tx.joins().insert(jb);
          tx.joins().update(jb.match(baselineB.rootEntryId(), null, T1).delivered(1L, T2));
        });

    // 对 Session A 执行完整深删除（按规范顺序：joins -> child threads -> parent -> entries -> session）
    store.transaction(
        tx -> {
          List<Long> allThreadsA = List.of(rootA, childA1, childA2).stream().sorted().toList();
          tx.threads().lockTree(rootA);
          for (Long threadId : allThreadsA) {
            tx.threads().lock(threadId);
          }

          assertEquals(2, tx.joins().deleteForThreads(List.of(childA1, childA2)));

          // 删除子线程
          assertEquals(2, tx.threads().delete(List.of(childA1, childA2), new DriverRegistry()));

          // 删除父线程
          assertEquals(1, tx.threads().delete(List.of(rootA), new DriverRegistry()));

          // 删除 Session A 的 entries
          assertTrue(tx.entries().delete(sessionA) > 0);

          // 删除 Session A
          assertTrue(tx.sessions().delete(sessionA));
          return null;
        });

    // 校验 Session A 及其所有级联事实已被彻底清除
    store.transaction(
        tx -> {
          assertTrue(tx.sessions().find(sessionA).isEmpty());
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.entries().loadPageBySession(sessionA, null, 1000));
          assertTrue(tx.threads().find(rootA).isEmpty());
          assertTrue(tx.threads().find(childA1).isEmpty());
          assertTrue(tx.threads().find(childA2).isEmpty());
          assertTrue(tx.joins().find(joinA1).isEmpty());
          assertTrue(tx.joins().find(joinA2).isEmpty());

          // 校验 Session B 毫发无损
          assertTrue(tx.sessions().find(sessionB).isPresent());
          assertTrue(tx.threads().find(rootB).isPresent());
          assertTrue(tx.threads().find(childB).isPresent());
          assertTrue(tx.joins().find(joinB).isPresent());
          assertEquals(1, loadCommandsByThread(tx, childB).size());
          assertEquals(1, loadCommandsByThread(tx, rootB).size());
          return null;
        });
  }

  @Test
  void findAncestorChainReturnsSingleRootAndHierarchy() {
    // 测试意图：验证 findAncestorChain 派生 head-to-root 祖先链（包含自身）。
    Long rootId = baseline.threadId();
    Long childId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long grandChildId = createChildThread(childId, baseline.sessionId(), baseline.rootEntryId());

    store.transaction(
        tx -> {
          assertEquals(List.of(rootId), tx.threads().findAncestorChain(rootId));
          assertEquals(List.of(childId, rootId), tx.threads().findAncestorChain(childId));
          assertEquals(
              List.of(grandChildId, childId, rootId), tx.threads().findAncestorChain(grandChildId));
          assertTrue(tx.threads().findAncestorChain(TestIds.id(999)).isEmpty());
          return null;
        });
  }

  @Test
  void lockTreeAcquiresLockOnRootThreadIdempotently() {
    // 测试意图：验证 lockTree 在根线程上加锁成功，且同一事务内可重入（幂等）。
    Long rootId = baseline.threadId();
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(rootId);
          tx.threads().lockTree(rootId); // 重复获取合法
        });
  }

  @Test
  void lockTreeMustPrecedeBusinessRowLocks() {
    // 测试意图：验证在已获取 Session 或 Thread 等行锁之后再调用 lockTree 抛出 IllegalStateException。
    Long rootId = baseline.threadId();

    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(rootId);
                  tx.threads().lockTree(rootId); // 锁序违背：行锁后禁止 tree lock
                }));

    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.sessions().lockForKeyShare(baseline.sessionId());
                  tx.threads().lockTree(rootId);
                }));
  }

  @Test
  void lockTreeAllowsSubsequentRowLocks() {
    // 测试意图：验证在 lockTree 成功获取后，后续获取 Session、Thread 等业务行锁正常执行。
    Long rootId = baseline.threadId();
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(rootId);
          tx.sessions().lockForKeyShare(baseline.sessionId());
          tx.threads().lock(rootId);
        });
  }

  @Test
  void sameTreeThreadWorkExceptionDoesNotLowerWorkTargetWatermark() {
    // 持有低位 Thread 的树锁只豁免本树 Work；随后获取低于原高水位的另一棵树的 Work 仍须拒绝。
    List<Long> threadIds =
        List.of(
                baseline.threadId(),
                seedThreadBaseline(store).threadId(),
                seedThreadBaseline(store).threadId())
            .stream()
            .sorted()
            .toList();
    WorkTarget low = new WorkTarget(WorkTargetType.THREAD, threadIds.get(0));
    WorkTarget mid = new WorkTarget(WorkTargetType.THREAD, threadIds.get(1));
    WorkTarget high = new WorkTarget(WorkTargetType.THREAD, threadIds.get(2));
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(low.id());
          for (Long threadId : threadIds) {
            tx.threads().lock(threadId).orElseThrow();
          }
          tx.work().request(high);
          tx.work().request(low);
          IllegalStateException violation =
              assertThrows(IllegalStateException.class, () -> tx.work().request(mid));
          assertTrue(violation.getMessage().contains(high.id().toString()));
        });
  }

  @Test
  void lockTreeEnforcesAscendingRootOrder() {
    // 测试意图：验证多 root 加锁时必须按数字 ID 升序获取，降序获取抛出 IllegalStateException。
    Long rootA = store.transaction(tx -> tx.nextId());
    Long rootB = store.transaction(tx -> tx.nextId());
    Long smaller = Long.compare(rootA, rootB) < 0 ? rootA : rootB;
    Long larger = smaller.equals(rootA) ? rootB : rootA;

    // 升序获取成功
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(smaller);
          tx.threads().lockTree(larger);
        });

    // 降序获取失败
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(larger);
                  tx.threads().lockTree(smaller);
                }));
  }

  @Test
  void countIncompleteChildJoinsCountsOnlyUnmatchedDirectChildJoinsOfParent() {
    // 测试意图：验证 countIncompleteChildJoins 只统计 parentThreadId 等于入参且尚未冻结 terminal 结果的直接子 Join：
    // 每条未匹配 Join 各占一个额度，已匹配或属于其他父 Thread 的 Join 不计入，不存在的父 Thread 返回 0。
    Long rootId = baseline.threadId();
    Long childId1 = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long childId2 = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long grandChildId = createChildThread(childId1, baseline.sessionId(), baseline.rootEntryId());
    Long nonExistentParentId = store.transaction(HarnessStore.Transaction::nextId);

    insertCommand(childId1, 1L, TestIds.key(1));
    insertCommand(childId1, 2L, TestIds.key(2));
    insertCommand(childId2, 1L, TestIds.key(3));
    insertCommand(grandChildId, 1L, TestIds.key(4));
    insertCommand(rootId, 1L, TestIds.key(5));

    store.transaction(
        tx -> {
          // 尚无任何 Join 时，不存在的父 Thread 与尚无子 Join 的父 Thread 均返回 0
          assertEquals(0, tx.joins().countIncompleteChildren(nonExistentParentId));
          assertEquals(0, tx.joins().countIncompleteChildren(rootId));
          assertEquals(0, tx.joins().countIncompleteChildren(childId1));
          return null;
        });

    Long joinId1 = TestIds.id(802);
    Long joinId2 = TestIds.id(803);
    Long joinId3 = TestIds.id(804);
    Long grandChildJoinId = TestIds.id(805);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(rootId);

          tx.threads().lock(childId1);
          tx.joins().insert(initialJoin(joinId1, rootId, childId1, 1L));
          tx.joins().insert(initialJoin(joinId2, rootId, childId1, 2L));

          tx.threads().lock(childId2);
          tx.joins().insert(initialJoin(joinId3, rootId, childId2, 1L));

          tx.threads().lock(grandChildId);
          tx.joins().insert(initialJoin(grandChildJoinId, childId1, grandChildId, 1L));
        });

    store.transaction(
        tx -> {
          // rootId 的直接未匹配子 Join：childId1 两条 + childId2 一条 = 3（孙级 Join 不计入）
          assertEquals(3, tx.joins().countIncompleteChildren(rootId));
          // childId1 的直接未匹配子 Join 只有孙级那一条
          assertEquals(1, tx.joins().countIncompleteChildren(childId1));
          assertEquals(0, tx.joins().countIncompleteChildren(childId2));
          assertEquals(0, tx.joins().countIncompleteChildren(nonExistentParentId));
          return null;
        });

    // 冻结 childId1 上一部分 Join 的 terminal 结果后，rootId 的计数随之下降
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId1);
          tx.joins()
              .update(
                  tx.joins()
                      .find(joinId1)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T1)
                      .delivered(1L, T1));
        });

    store.transaction(
        tx -> {
          assertEquals(2, tx.joins().countIncompleteChildren(rootId));
          // childId1 的孙级 Join 仍未匹配，计数不变
          assertEquals(1, tx.joins().countIncompleteChildren(childId1));
          return null;
        });
  }

  @Test
  void hasIncompleteOwnerChildJoinMatchesOnlyUnmatchedOwnerSettlementJoins() {
    // 测试意图：owner 结算义务只识别直接 parent 下未冻结的 SETTLE_OWNER_TURN Join；
    // NOTIFY_PARENT、已匹配及其他父 Thread 的 Join 都不计入。
    Long rootId = baseline.threadId();
    Long notifyChildId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long settleChildId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());
    Long nonExistentParentId = store.transaction(HarnessStore.Transaction::nextId);

    insertCommand(notifyChildId, 1L, TestIds.key(1));
    insertCommand(settleChildId, 1L, TestIds.key(2));

    store.transaction(
        tx -> {
          assertFalse(tx.joins().hasIncompleteOwnerChild(rootId));
          assertFalse(tx.joins().hasIncompleteOwnerChild(nonExistentParentId));
          return null;
        });

    Long notifyJoinId = TestIds.id(811);
    Long settleJoinId = TestIds.id(812);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(notifyChildId);
          tx.joins().insert(initialJoin(notifyJoinId, rootId, notifyChildId, 1L));

          tx.threads().lock(settleChildId);
          tx.joins().insert(settleOwnerJoin(settleJoinId, rootId, settleChildId, 1L));
        });

    store.transaction(
        tx -> {
          assertTrue(tx.joins().hasIncompleteOwnerChild(rootId));
          assertFalse(tx.joins().hasIncompleteOwnerChild(settleChildId));
          assertFalse(tx.joins().hasIncompleteOwnerChild(nonExistentParentId));
          return null;
        });

    // 冻结结果后不构成未完成义务。
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(settleChildId);
          tx.joins()
              .update(
                  tx.joins()
                      .find(settleJoinId)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T1));
        });
    store.transaction(
        tx -> {
          assertFalse(tx.joins().hasIncompleteOwnerChild(rootId));
          return null;
        });
  }

  @Test
  void hasIncompleteOwnerChildJoinRejectsNullArgument() {
    // 测试意图：查询参数不能为 null。
    assertThrows(
        NullPointerException.class,
        () -> inTransaction(store, tx -> tx.joins().hasIncompleteOwnerChild(null)));
  }

  @Test
  void countIncompleteSubagentJoinsCountsUnmatchedJoinsAcrossAllRoots() {
    // 测试意图：验证 countIncompleteSubagentJoins 全局统计尚未冻结 terminal 结果且 parentThreadId 非空的 Join：
    // 跨 root 聚合、包含更深后代，匹配或删除 Join 都会改变计数。
    Baseline other = seedThreadBaseline(store);
    Long rootA = baseline.threadId();
    Long rootB = other.threadId();

    store.transaction(
        tx -> {
          assertEquals(0, tx.joins().countIncompleteSubagent());
          return null;
        });

    Long childA1 = createChildThread(rootA, baseline.sessionId(), baseline.rootEntryId());
    Long childA2 = createChildThread(rootA, baseline.sessionId(), baseline.rootEntryId());
    Long grandChildA1 = createChildThread(childA1, baseline.sessionId(), baseline.rootEntryId());
    Long childB1 = createChildThread(rootB, other.sessionId(), other.rootEntryId());

    insertCommand(childA1, 1L, TestIds.key(1));
    insertCommand(childA2, 1L, TestIds.key(2));
    insertCommand(grandChildA1, 1L, TestIds.key(3));
    insertCommand(childB1, 1L, TestIds.key(4));
    insertCommand(rootA, 1L, TestIds.key(5));
    insertCommand(childA1, 2L, TestIds.key(6));
    insertCommand(rootB, 1L, TestIds.key(7));

    Long joinA1Id = TestIds.id(902);
    Long grandChildJoinId = TestIds.id(903);
    Long joinA2Id = TestIds.id(904);
    Long joinB1Id = TestIds.id(905);

    inTransaction(
        store,
        tx -> {
          // 必须先按 Long 升序完成全部 Thread 行锁，再插入 Join（store 强制严格升序锁序）。
          for (Long threadId :
              List.of(rootA, childA1, childA2, grandChildA1, childB1).stream().sorted().toList()) {
            tx.threads().lock(threadId);
          }
          tx.joins().insert(initialJoin(joinA1Id, rootA, childA1, 1L));
          // 更深的后代 Join（父为 childA1）同样计入全局未完成计数
          tx.joins().insert(initialJoin(grandChildJoinId, childA1, grandChildA1, 1L));
          tx.joins().insert(initialJoin(joinA2Id, rootA, childA2, 1L));
          tx.joins().insert(initialJoin(joinB1Id, rootB, childB1, 1L));
        });

    store.transaction(
        tx -> {
          // 4 条带父未匹配 Join（跨 rootA / rootB、含孙级）
          assertEquals(4, tx.joins().countIncompleteSubagent());
          return null;
        });

    // 冻结 joinA1 的 terminal 结果：全局未完成计数 -1
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childA1);
          tx.joins()
              .update(
                  tx.joins()
                      .find(joinA1Id)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T1)
                      .delivered(1L, T1));
        });

    store.transaction(
        tx -> {
          assertEquals(3, tx.joins().countIncompleteSubagent());
          return null;
        });

    // child 与 parent 同时在删除集合内时，未匹配 Join 可随两端一起清理并立即从计数中移除
    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(rootA);
              tx.threads().lock(rootA);
              tx.threads().lock(childA2);
              return tx.joins().deleteForThreads(List.of(rootA, childA2));
            });
    assertEquals(1, deleted);

    store.transaction(
        tx -> {
          assertEquals(2, tx.joins().countIncompleteSubagent());
          return null;
        });

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(grandChildA1);
          tx.joins()
              .update(
                  tx.joins()
                      .find(grandChildJoinId)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T1)
                      .delivered(2L, T1));
        });

    store.transaction(
        tx -> {
          assertEquals(1, tx.joins().countIncompleteSubagent());
          return null;
        });

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childB1);
          tx.joins()
              .update(
                  tx.joins()
                      .find(joinB1Id)
                      .orElseThrow()
                      .match(other.rootEntryId(), null, T1)
                      .delivered(1L, T1));
        });

    store.transaction(
        tx -> {
          assertEquals(0, tx.joins().countIncompleteSubagent());
          return null;
        });
  }

  @Test
  void joinAdmissionLockPrecedesTreeAndRowLocks() {
    // 测试意图：验证全局 Join 准入锁只能在事务内最先获取——准入后再取 tree / Thread 锁合法且准入锁幂等；
    // 已取 tree 锁或业务行锁后再取准入锁必须确定性拒绝，保证 admission -> tree -> row 的锁序。
    Long rootId = baseline.threadId();
    inTransaction(
        store,
        tx -> {
          tx.joins().lockAdmission();
          tx.joins().lockAdmission();
          tx.threads().lockTree(rootId);
          tx.threads().lock(rootId);
        });

    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(rootId);
                  tx.joins().lockAdmission();
                }));

    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(rootId);
                  tx.joins().lockAdmission();
                }));
  }

  @Test
  void busyChildDuplicateJoinsQuotaCountsEachUnmatchedJoinNotThreadState() {
    // 测试意图：验证并发配额按尚未冻结 terminal 结果的 Join 计数而非线程执行控制状态：同一忙碌子线程挂载的
    // 多条未匹配 Join 各占一个额度，全部匹配后额度清零，而子线程自身仍保持 RUNNABLE。
    Long rootId = baseline.threadId();
    Long childId = createChildThread(rootId, baseline.sessionId(), baseline.rootEntryId());

    Long inv1 = store.transaction(HarnessStore.Transaction::nextId);
    Long inv2 = store.transaction(HarnessStore.Transaction::nextId);
    insertCommand(rootId, 1L, TestIds.key(1));
    insertCommand(rootId, 2L, TestIds.key(2));

    // 插入两条针对同一 childId 的未匹配 Join
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.commands()
              .insert(
                  List.of(
                      command(childId, 1L, TestIds.key(tx.nextId())),
                      command(childId, 2L, TestIds.key(tx.nextId()))));
          tx.joins().insert(initialJoin(inv1, rootId, childId, 1L));
          tx.joins().insert(initialJoin(inv2, rootId, childId, 2L));
        });

    store.transaction(
        tx -> {
          // 两条未匹配 Join 各占一个额度，与子线程数量无关
          assertEquals(2, tx.joins().countIncompleteChildren(rootId));
          assertEquals(2, tx.joins().countIncompleteSubagent());
          return null;
        });

    // 两条 Join 均冻结 terminal 结果后额度清零
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins()
              .update(
                  tx.joins()
                      .find(inv1)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T1)
                      .delivered(1L, T1));
          tx.joins()
              .update(
                  tx.joins()
                      .find(inv2)
                      .orElseThrow()
                      .match(baseline.rootEntryId(), null, T2)
                      .delivered(2L, T2));
        });

    store.transaction(
        tx -> {
          assertEquals(0, tx.joins().countIncompleteChildren(rootId));
          assertEquals(0, tx.joins().countIncompleteSubagent());
          // 额度清零与线程执行控制状态无关：子线程持久状态仍为 RUNNABLE
          assertEquals(
              ThreadExecutionControl.RUNNABLE,
              tx.threads().find(childId).orElseThrow().executionControl());
          return null;
        });
  }

  @Test
  void countIncompleteChildJoinsRejectsNullArgument() {
    // 测试意图：验证 countIncompleteChildJoins 对 null 参数抛出 NullPointerException。
    assertThrows(
        NullPointerException.class,
        () -> inTransaction(store, tx -> tx.joins().countIncompleteChildren(null)));
  }

  @Test
  void deleteThreadsRequiresHeldTreeLockOnSameRoot() {
    // 测试意图：验证 deleteThreads 必须在当前事务已获取每个目标线程所属 execution tree 的 tree lock 下执行；
    // 未加 tree lock 或持有其他不同 tree 的 lock 时均抛出 IllegalStateException。
    Long rootA = baseline.threadId();
    Long childA = createChildThread(rootA, baseline.sessionId(), baseline.rootEntryId());

    Baseline baselineB = seedThreadBaseline(store);
    Long rootB = baselineB.threadId();

    // 1. 无 tree lock：删除 childA 抛出 IllegalStateException
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childA);
                  tx.threads().delete(List.of(childA), new DriverRegistry());
                }));

    // 2. 持有错误 tree 的 lock（rootB 而非 rootA）：抛出 IllegalStateException
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(rootB);
                  tx.threads().lock(childA);
                  tx.threads().delete(List.of(childA), new DriverRegistry());
                }));

    // 3. 正确持有 rootA 的 tree lock：成功删除 childA
    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(rootA);
              tx.threads().lock(childA);
              return tx.threads().delete(List.of(childA), new DriverRegistry());
            });
    assertEquals(1, deleted);
    assertTrue(store.transaction(tx -> tx.threads().find(childA)).isEmpty());
  }

  @Test
  void deleteThreadsCrossTreeBatchEnforcesEachTreeLocked() {
    // 测试意图：验证跨树批次 deleteThreads 要求批内每个线程对应的 tree root 均已被 lockTree 锁定；
    // 若只锁了部分树，则抛出 IllegalStateException；全锁定后允许原子删除跨树线程。
    Baseline baselineB = seedThreadBaseline(store);
    Long rootA = baseline.threadId();
    Long rootB = baselineB.threadId();

    Long smallerRoot = Long.compare(rootA, rootB) < 0 ? rootA : rootB;
    Long largerRoot = smallerRoot.equals(rootA) ? rootB : rootA;

    // 1. 跨树批次只锁了 smallerRoot 的树，未锁 largerRoot 的树：抛出 IllegalStateException
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(smallerRoot);
                  tx.threads().lock(smallerRoot);
                  tx.threads().lock(largerRoot);
                  tx.threads().delete(List.of(smallerRoot, largerRoot), new DriverRegistry());
                }));

    // 2. 跨树批次按数字 ID 锁定两棵树及两个线程：成功删除 2 个根线程
    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(smallerRoot);
              tx.threads().lockTree(largerRoot);
              tx.threads().lock(smallerRoot);
              tx.threads().lock(largerRoot);
              return tx.threads().delete(List.of(smallerRoot, largerRoot), new DriverRegistry());
            });
    assertEquals(2, deleted);
    assertTrue(store.transaction(tx -> tx.threads().find(rootA)).isEmpty());
    assertTrue(store.transaction(tx -> tx.threads().find(rootB)).isEmpty());
  }

  @Test
  void updateJoinValidatesTerminalOwnershipAndFinalAnswerPlacement() {
    // 测试意图：冻结 Join 回执时 terminal 必须落在子线程分支、TurnEnd 必须归子线程所有，
    // 且 ASSISTANT final answer 必须位于源命令应用 Entry 之后。
    Long childId =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(childId, 1L, TestIds.key(1));
    insertCommand(baseline.threadId(), 1L, TestIds.key(3));
    ChildTurn earlier =
        insertCompletedChildTurn(childId, baseline.sessionId(), baseline.rootEntryId());
    ChildTurn source = insertCompletedChildTurn(childId, baseline.sessionId(), earlier.turnEndId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          ThreadCommand queued = queuedCommand(tx, childId, 1L);
          tx.commands().update(List.of(queued.markApplied(source.turnStartId())));
        });

    // 正向：terminal 为子线程 Turn 的 TURN_END，final answer 为源应用之后的 ASSISTANT。
    Long acceptedInvocation = TestIds.id(200);
    insertJoin(childId, acceptedInvocation, 1L);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childId);
          tx.joins()
              .update(
                  tx.joins()
                      .find(acceptedInvocation)
                      .orElseThrow()
                      .match(source.turnEndId(), source.assistantId(), T2)
                      .delivered(1L, T2));
        });
    ThreadJoin stored = store.transaction(tx -> tx.joins().find(acceptedInvocation).orElseThrow());
    assertEquals(source.turnEndId(), stored.terminalEntryId());
    assertEquals(source.assistantId(), stored.finalAnswerEntryId());

    // 负向：final answer 位于源应用 Entry 之前（更早 Turn 的 ASSISTANT，位于 terminal 路径但早于源）。
    Long earlyInvocation = TestIds.id(201);
    insertJoin(childId, earlyInvocation, 1L);
    assertJoinRejected(
        "join final answer entry must follow the applied source entry",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins()
                      .update(
                          tx.joins()
                              .find(earlyInvocation)
                              .orElseThrow()
                              .match(source.turnEndId(), earlier.assistantId(), T2)
                              .delivered(1L, T2));
                }));

    // 负向：terminal TURN_END 由其它线程拥有。
    ChildTurn foreignTurn =
        insertCompletedChildTurn(baseline.threadId(), baseline.sessionId(), source.turnEndId());
    Long foreignInvocation = TestIds.id(202);
    insertJoin(childId, foreignInvocation, 1L);
    assertJoinRejected(
        "join terminal turn must be owned by the child thread",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins()
                      .update(
                          tx.joins()
                              .find(foreignInvocation)
                              .orElseThrow()
                              .match(foreignTurn.turnEndId(), foreignTurn.assistantId(), T2)
                              .delivered(1L, T2));
                }));

    // 负向：源命令尚未 APPLIED 时不允许冻结 ASSISTANT final answer。
    insertCommand(childId, 2L, TestIds.key(2));
    Long unappliedInvocation = TestIds.id(203);
    insertJoin(childId, unappliedInvocation, 2L);
    assertJoinRejected(
        "join final answer requires an applied source command",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(childId);
                  tx.joins()
                      .update(
                          tx.joins()
                              .find(unappliedInvocation)
                              .orElseThrow()
                              .match(source.turnEndId(), source.assistantId(), T2)
                              .delivered(1L, T2));
                }));
  }

  /** 断言 Join 更新被拒绝且异常信息包含给定片段。 */
  private static void assertJoinRejected(String fragment, Runnable action) {
    IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, action::run);
    assertTrue(ex.getMessage().contains(fragment), () -> "unexpected message: " + ex.getMessage());
  }

  /** 子线程自有 Turn 的三个定位 Entry（TURN_START / ASSISTANT 结果 / TURN_END）。 */
  @Test
  void childJobFactsCountOnlyTheCurrentSourceAndExcludeNonNotificationJoins() {
    Long child =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(child, 1L, TestIds.key(701));
    ChildTurn old = insertCompletedChildTurn(child, baseline.sessionId(), baseline.rootEntryId());
    ChildTurn current = insertCompletedChildTurn(child, baseline.sessionId(), old.turnEndId());
    insertJoin(child, TestIds.id(702), 1L);
    Long ownerChild =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(ownerChild, 1L, TestIds.key(703));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(ownerChild);
          tx.joins().insert(settleOwnerJoin(TestIds.id(704), baseline.threadId(), ownerChild, 1L));
        });
    inTransaction(
        store,
        tx -> {
          var thread = tx.threads().lock(child).orElseThrow();
          tx.commands()
              .update(List.of(queuedCommand(tx, child, 1L).markApplied(current.turnStartId())));
          tx.threads().update(thread.advanceHead(current.turnEndId(), T2));
        });
    var facts = store.transaction(tx -> tx.joins().loadChildJobFacts(baseline.threadId()));
    assertEquals(1, facts.size());
    assertEquals(child, facts.getFirst().childThreadId());
    assertFalse(facts.getFirst().stopped());
    assertEquals(1, facts.getFirst().turns());
    assertEquals(0, facts.getFirst().toolCalls());
    assertNull(facts.getFirst().toolName());
    assertEquals(0, facts.getFirst().childJoins());
    assertEquals(0, facts.getFirst().shellJobs());
    assertTrue(store.transaction(tx -> tx.joins().loadChildJobFacts(child)).isEmpty());
  }

  private Long seedClosedAppliedChild(int idSeed) {
    Long child =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    insertCommand(child, 1L, TestIds.key(idSeed));
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(child).orElseThrow();
          Long turnStart = tx.nextId();
          tx.entries()
              .insert(
                  turnStartEntry(turnStart, baseline.sessionId(), thread.headEntryId(), child, T1));
          Long user = tx.nextId();
          tx.entries()
              .insert(new Entry(user, baseline.sessionId(), turnStart, userMessagePayload(), T1));
          Long end = tx.nextId();
          Long assistant = tx.nextId();
          tx.entries().insert(assistantEntry(assistant, baseline.sessionId(), user, T1));
          tx.entries()
              .insert(
                  new Entry(
                      end,
                      baseline.sessionId(),
                      assistant,
                      new TurnEndPayload(turnStart, TurnEndOutcome.COMPLETED, false, null),
                      T1));
          tx.commands().update(List.of(queuedCommand(tx, child, 1L).markApplied(turnStart)));
          tx.threads().update(thread.advanceHead(end, T2));
          return null;
        });
    insertJoin(child, TestIds.id(idSeed + 400), 1L);
    return child;
  }

  private void addNotifyJoinOn(Long parentId, Long invocationId) {
    Long grandchild = createChildThread(parentId, baseline.sessionId(), baseline.rootEntryId());
    insertCommand(grandchild, 1L, CommandKeyKind.SUBAGENT_INPUT.forInvocation(invocationId));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(grandchild);
          tx.joins().insert(initialJoin(invocationId, parentId, grandchild, 1L));
        });
  }

  @Test
  void childJobFactsCountSourceRangeTurnsAndAssistantToolCalls() {
    Long child =
        createChildThread(baseline.threadId(), baseline.sessionId(), baseline.rootEntryId());
    ChildTurn old = insertCompletedChildTurn(child, baseline.sessionId(), baseline.rootEntryId());
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(child).orElseThrow();
          tx.threads().update(thread.advanceHead(old.turnEndId(), T1));
          return null;
        });
    insertCommand(child, 1L, TestIds.key(8801));
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(child).orElseThrow();
          Long turnStart = tx.nextId();
          tx.entries()
              .insert(turnStartEntry(turnStart, baseline.sessionId(), old.turnEndId(), child, T2));
          Long user = tx.nextId();
          tx.entries()
              .insert(new Entry(user, baseline.sessionId(), turnStart, userMessagePayload(), T2));
          Long assistant = tx.nextId();
          tx.entries()
              .insert(
                  assistantEntry(
                      assistant, baseline.sessionId(), user, T2, "tool-call-1", "tool-call-2"));
          tx.commands().update(List.of(queuedCommand(tx, child, 1L).markApplied(turnStart)));
          tx.threads().update(thread.advanceHead(assistant, T2));
          return null;
        });
    insertJoin(child, TestIds.id(8802), 1L);

    var fact =
        store.transaction(tx -> tx.joins().loadChildJobFacts(baseline.threadId())).getFirst();
    assertEquals(1, fact.turns(), "只计源命令应用后的 INPUT / CONTINUATION 轮，不含此前旧轮");
    assertEquals(2, fact.toolCalls(), "统计 ASSISTANT 工具调用，不是工具槽位或 TOOL 消息数");
    assertEquals(0, fact.childJoins());
    assertEquals(0, fact.shellJobs());
  }

  @Test
  void childJobFactsExposeRawBackgroundCountsWithoutStatusGating() {
    Long waiting = seedClosedAppliedChild(8811);
    Long pendingInput = seedClosedAppliedChild(8821);

    addNotifyJoinOn(waiting, TestIds.id(8812));
    addNotifyJoinOn(waiting, TestIds.id(8813));
    addNotifyJoinOn(pendingInput, TestIds.id(8822));
    insertCommand(pendingInput, 2L, TestIds.key(8823));

    var facts = store.transaction(tx -> tx.joins().loadChildJobFacts(baseline.threadId()));
    assertEquals(2, childFact(facts, waiting).childJoins());
    assertEquals(0, childFact(facts, waiting).shellJobs());
    assertEquals(1, childFact(facts, pendingInput).childJoins(), "Join 计数是原始事实，活动状态裁剪由上层负责");
    assertEquals(0, childFact(facts, pendingInput).shellJobs());
  }

  private static ChildJobFacts childFact(List<ChildJobFacts> facts, Long childId) {
    return facts.stream()
        .filter(fact -> fact.childThreadId().equals(childId))
        .findFirst()
        .orElseThrow();
  }

  private record ChildTurn(Long turnStartId, Long assistantId, Long turnEndId) {}

  /** 在 {@code parentEntryId} 下插入一个结构合法的 COMPLETED Turn，其 TURN_START 由 {@code ownerThreadId} 拥有。 */
  private ChildTurn insertCompletedChildTurn(
      Long ownerThreadId, Long sessionId, Long parentEntryId) {
    return store.transaction(
        tx -> {
          Long turnStartId = tx.nextId();
          tx.entries()
              .insert(turnStartEntry(turnStartId, sessionId, parentEntryId, ownerThreadId, T1));
          Long userId = tx.nextId();
          tx.entries().insert(new Entry(userId, sessionId, turnStartId, userMessagePayload(), T1));
          Long assistantId = tx.nextId();
          tx.entries().insert(assistantEntry(assistantId, sessionId, userId, T1));
          Long turnEndId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      sessionId,
                      assistantId,
                      new TurnEndPayload(turnStartId, TurnEndOutcome.COMPLETED, false, null),
                      T1));
          return new ChildTurn(turnStartId, assistantId, turnEndId);
        });
  }

  /** 按 sequence 取队列命令。 */
  private static ThreadCommand queuedCommand(
      HarnessStore.Transaction tx, Long threadId, long sequence) {
    return tx.commands().loadQueued(threadId).stream()
        .filter(command -> command.sequence() == sequence)
        .findFirst()
        .orElseThrow();
  }

  /** 写入一个未匹配的 Join 回执。 */
  private void insertJoin(Long childThreadId, Long invocationId, long sourceCommandSequence) {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(childThreadId);
          tx.joins()
              .insert(
                  initialJoin(
                      invocationId, baseline.threadId(), childThreadId, sourceCommandSequence));
        });
  }
}
