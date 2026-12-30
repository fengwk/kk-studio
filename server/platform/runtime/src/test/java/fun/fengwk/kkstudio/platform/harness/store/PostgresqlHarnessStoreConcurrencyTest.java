package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.insertChildEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.Work;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

class PostgresqlHarnessStoreConcurrencyTest {

  private HarnessStore store;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
  }

  /** 两事务在插入前同时就绪；数据库唯一索引必须裁决恰好一个赢家，败方不留行。 */
  @Test
  void concurrentSameRootNamesHaveExactlyOneWinner() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Boolean> first = executor.submit(() -> insertSameName(baseline, ready, start));
      Future<Boolean> second = executor.submit(() -> insertSameName(baseline, ready, start));
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();
      assertEquals(
          1,
          (first.get(10, TimeUnit.SECONDS) ? 1 : 0) + (second.get(10, TimeUnit.SECONDS) ? 1 : 0));
    }
    assertEquals(
        2, store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).size());
    assertEquals(
        1L,
        store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).stream()
            .filter(t -> t.name().equals("contended"))
            .count());
  }

  private boolean insertSameName(Baseline baseline, CountDownLatch ready, CountDownLatch start) {
    try {
      return store.transaction(
          tx -> {
            tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
            Long threadId = tx.nextId();
            ready.countDown();
            await(start);
            tx.threads()
                .insert(
                    StoreTestSupport.siblingRoot(
                        threadId, baseline.sessionId(), baseline.rootEntryId(), "contended"));
            return true;
          });
    } catch (DomainException conflict) {
      assertEquals(DomainErrorCode.CONFLICT, conflict.code());
      assertEquals(HarnessConflictReason.THREAD_NAME_CONFLICT.name(), conflict.reason());
      return false;
    }
  }

  @Test
  void simultaneousClaimsProduceExactlyOneLeaseOwner() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.work().request(target);
        });

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Optional<ClaimedWork>> first =
          executor.submit(() -> claimAfterBarrier(UUID.randomUUID(), ready, start));
      Future<Optional<ClaimedWork>> second =
          executor.submit(() -> claimAfterBarrier(UUID.randomUUID(), ready, start));
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();

      List<Optional<ClaimedWork>> outcomes =
          List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
      assertEquals(1L, outcomes.stream().filter(Optional::isPresent).count());
      assertEquals(
          target, outcomes.stream().flatMap(Optional::stream).findFirst().orElseThrow().target());
    }
  }

  @Test
  void skipLockedClaimsTheNextDueTargetWithoutWaiting() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    Long secondThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.siblingRoot(
                          id, baseline.sessionId(), baseline.rootEntryId(), "sibling"));
              return id;
            });
    WorkTarget firstTarget = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    WorkTarget secondTarget = new WorkTarget(WorkTargetType.THREAD, secondThreadId);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.work().request(firstTarget);
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(secondThreadId);
          tx.work().request(secondTarget);
        });

    CountDownLatch firstLocked = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Void> holder =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.work().lock(firstTarget).orElseThrow();
                        firstLocked.countDown();
                        await(releaseFirst);
                        return null;
                      }));
      assertTrue(firstLocked.await(10, TimeUnit.SECONDS));

      Future<Optional<ClaimedWork>> claimer =
          executor.submit(
              () ->
                  store.transaction(
                      tx ->
                          tx.work()
                              .claimNext(
                                  WorkTargetType.THREAD,
                                  UUID.randomUUID(),
                                  Duration.ofSeconds(60),
                                  null)));
      try {
        ClaimedWork claimed = claimer.get(3, TimeUnit.SECONDS).orElseThrow();
        assertEquals(secondTarget, claimed.target());
      } finally {
        releaseFirst.countDown();
      }
      holder.get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void reversedThreadLocksAreRejectedBeforePostgresqlCanDeadlock() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    Long higherThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.siblingRoot(
                          id, baseline.sessionId(), baseline.rootEntryId(), "sibling"));
              return id;
            });
    CountDownLatch firstLocksAcquired = new CountDownLatch(2);

    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Boolean> ascending =
          executor.submit(
              () -> lockThreadPair(baseline.threadId(), higherThreadId, firstLocksAcquired));
      Future<Boolean> descending =
          executor.submit(
              () -> lockThreadPair(higherThreadId, baseline.threadId(), firstLocksAcquired));

      assertTrue(ascending.get(10, TimeUnit.SECONDS));
      assertFalse(descending.get(10, TimeUnit.SECONDS));
    }
  }

  /**
   * 同一 Session 内的两个 sibling Thread：输入接受的锁序是 Session KEY SHARE -&gt; Thread FOR UPDATE。 KEY SHARE
   * 锁彼此兼容，因此两个事务能同时持有同一 Session 的 KEY SHARE 与各自 Thread 的 FOR UPDATE 锁 —— 证明 sibling acceptance 不会被
   * Session 级锁串行化（若误用 FOR UPDATE 锁 Session，第二个事务会在此处死等而非双方都到达 barrier）。
   */
  @Test
  void siblingThreadsKeyShareTheSameSessionAndLockTheirOwnThreadsConcurrently() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    Long siblingId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.siblingRoot(
                          id, baseline.sessionId(), baseline.rootEntryId(), "sibling"));
              return id;
            });

    CountDownLatch bothAcquired = new CountDownLatch(2);
    CountDownLatch releaseBoth = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Boolean> first =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
                        tx.threads().lock(baseline.threadId()).orElseThrow();
                        bothAcquired.countDown();
                        await(releaseBoth);
                        // 按 accept 阻塞式取回自己的 Thread 行锁完成收尾。
                        tx.threads().lock(baseline.threadId()).orElseThrow();
                        return true;
                      }));
      Future<Boolean> second =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.sessions().lockForKeyShare(baseline.sessionId()).orElseThrow();
                        tx.threads().lock(siblingId).orElseThrow();
                        bothAcquired.countDown();
                        await(releaseBoth);
                        tx.threads().lock(siblingId).orElseThrow();
                        return true;
                      }));
      // 双方都拿到同一 Session 的 KEY SHARE + 各自 Thread 的 FOR UPDATE：sibling 不互斥、不 deadlock。
      assertTrue(bothAcquired.await(10, TimeUnit.SECONDS));
      releaseBoth.countDown();
      assertTrue(first.get(10, TimeUnit.SECONDS));
      assertTrue(second.get(10, TimeUnit.SECONDS));
    }
  }

  /** 同 Session 两个 NEW_THREAD 初始创建：KEY SHARE 锁彼此兼容，新 Thread 各自插入、互不串行化。 */
  @Test
  void concurrentNewThreadsKeyShareTheSameSessionWithoutSerialization() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    CountDownLatch bothAcquired = new CountDownLatch(2);
    CountDownLatch releaseBoth = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Long> first =
          executor.submit(
              () ->
                  createNewThread(
                      baseline.sessionId(), baseline.rootEntryId(), bothAcquired, releaseBoth));
      Future<Long> second =
          executor.submit(
              () ->
                  createNewThread(
                      baseline.sessionId(), baseline.rootEntryId(), bothAcquired, releaseBoth));
      // 双方都拿到同一 Session 的 KEY SHARE 并各自插入新 Thread：若误用 FOR UPDATE 锁 Session，第二个事务会在此处死等。
      assertTrue(bothAcquired.await(10, TimeUnit.SECONDS));
      releaseBoth.countDown();
      first.get(10, TimeUnit.SECONDS);
      second.get(10, TimeUnit.SECONDS);
    }
    // 两个新 Thread 都落库，且属于同一 Session。
    assertEquals(
        3, store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).size());
  }

  private Long createNewThread(
      Long sessionId, Long rootEntryId, CountDownLatch bothAcquired, CountDownLatch releaseBoth) {
    return store.transaction(
        tx -> {
          // NEW_THREAD 路径：KEY SHARE Session（不 FOR UPDATE），新 Thread 直接指向既有 Entry（不复制 Entry）。
          tx.sessions().lockForKeyShare(sessionId).orElseThrow();
          Long threadId = tx.nextId();
          tx.threads()
              .insert(
                  StoreTestSupport.siblingRoot(
                      threadId, sessionId, rootEntryId, "new-" + threadId));
          bothAcquired.countDown();
          await(releaseBoth);
          // 收尾：阻塞式取回自己的 Thread 行锁（与接受路径的锁持有语义一致）。
          tx.threads().lock(threadId).orElseThrow();
          return threadId;
        });
  }

  @Test
  void concurrentNewWakeSurvivesCompletionOfTheOlderClaim() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.work().request(target);
        });
    // accept 的 due 由数据库权威时间写入，先记录初始值用于断言后置 min 语义（不在 JVM 侧假设绝对时刻）。
    Work initial = store.transaction(tx -> tx.work().find(target)).orElseThrow();
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();

    CountDownLatch wakeWritten = new CountDownLatch(1);
    CountDownLatch releaseWake = new CountDownLatch(1);
    CountDownLatch completionStarted = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Void> requester =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.threads().lock(baseline.threadId()).orElseThrow();
                        tx.work().request(target);
                        wakeWritten.countDown();
                        await(releaseWake);
                        return null;
                      }));
      assertTrue(wakeWritten.await(10, TimeUnit.SECONDS));

      Future<Optional<Work>> completion =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        completionStarted.countDown();
                        return tx.work().complete(claim);
                      }));
      assertTrue(completionStarted.await(10, TimeUnit.SECONDS));
      try {
        assertThrows(TimeoutException.class, () -> completion.get(200, TimeUnit.MILLISECONDS));
      } finally {
        releaseWake.countDown();
      }
      requester.get(10, TimeUnit.SECONDS);
      Work remaining = completion.get(10, TimeUnit.SECONDS).orElseThrow();
      assertEquals(2L, remaining.wakeVersion());
      assertNull(remaining.leaseToken());
      assertNull(remaining.leaseUntil());
    }

    Work stored = store.transaction(tx -> tx.work().find(target).orElseThrow());
    assertEquals(2L, stored.wakeVersion());
    assertEquals(initial.availableAt(), stored.availableAt());
    assertNull(stored.leaseToken());
  }

  @Test
  void requestWithoutOwnerLockCannotResurrectControlDeletedWork() throws Exception {
    Baseline baseline = seedThreadBaseline(store);
    WorkTarget target = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.work().request(target);
        });

    CountDownLatch deleted = new CountDownLatch(1);
    CountDownLatch releaseDelete = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Void> control =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.threads().lock(baseline.threadId()).orElseThrow();
                        assertTrue(tx.work().delete(target));
                        deleted.countDown();
                        await(releaseDelete);
                        return null;
                      }));
      assertTrue(deleted.await(10, TimeUnit.SECONDS));

      Future<Void> staleRequester =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.work().request(target);
                        return null;
                      }));
      try {
        ExecutionException failure =
            assertThrows(ExecutionException.class, () -> staleRequester.get(3, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof IllegalStateException);
      } finally {
        releaseDelete.countDown();
      }
      control.get(10, TimeUnit.SECONDS);
    }
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
  }

  @Test
  void deepDeleteWaitsForModelCallbackBeforeLockingItsWork() throws Exception {
    // Model callback 的规范锁序是 Model -> Work；深删必须先等 Model，再锁 Work，不能反向形成数据库死锁。
    TurnBaseline baseline = seedTurnBaseline(store);
    Long modelId = id(100L);
    WorkTarget target = new WorkTarget(BuiltinWorkType.MODEL, modelId);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  modelInvocation(
                      modelId,
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      ModelInvocationStatus.READY,
                      null,
                      T1));
          tx.work().request(target);
        });
    ClaimedWork claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            BuiltinWorkType.MODEL, UUID.randomUUID(), Duration.ofSeconds(60), null))
            .orElseThrow();

    CountDownLatch modelLocked = new CountDownLatch(1);
    CountDownLatch continueToWork = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Boolean> callback =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
                        modelLocked.countDown();
                        await(continueToWork);
                        return tx.work().lockClaimed(claim).isPresent();
                      }));
      assertTrue(modelLocked.await(10, TimeUnit.SECONDS));

      Future<Boolean> deletion =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        tx.threads().lockTree(baseline.threadId());
                        tx.threads().lock(baseline.threadId()).orElseThrow();
                        return tx.threads()
                                .delete(
                                    List.of(baseline.threadId()),
                                    builtinRegistry(
                                        store,
                                        (threadId, rootSessionId, path, preparationJson) -> null))
                            == 1;
                      }));
      try {
        assertThrows(TimeoutException.class, () -> deletion.get(200, TimeUnit.MILLISECONDS));
      } finally {
        continueToWork.countDown();
      }

      assertTrue(callback.get(10, TimeUnit.SECONDS));
      assertTrue(deletion.get(10, TimeUnit.SECONDS));
    }

    assertTrue(store.transaction(tx -> tx.threads().find(baseline.threadId())).isEmpty());
    assertTrue(store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId)).isEmpty());
    assertTrue(store.transaction(tx -> tx.work().find(target)).isEmpty());
  }

  @Test
  void reversedConcurrentToolBatchesUseOneCanonicalDatabaseLockOrder() throws Exception {
    TurnBaseline baseline = seedTurnBaseline(store);
    // SUCCEEDED assistant 由同一 request/response 经 mapper 派生（strict attach 校验要求全等）。
    // 请求带 bash binding，使 assistant ToolCall renderer 与 ToolInvocation binding 全等。
    var request = succeededRequest();
    var response = assistantResponse("call-1", "call-2");
    Long userEntryId =
        insertChildEntry(
            store, baseline.sessionId(), baseline.turnStartEntryId(), userMessagePayload());
    Long assistantEntryId =
        insertChildEntry(
            store, baseline.sessionId(), userEntryId, mappedAssistant(request, response, T1));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      id(1L),
                      baseline.threadId(),
                      baseline.turnStartEntryId(),
                      baseline.turnStartEntryId(),
                      request,
                      ModelInvocationStatus.READY,
                      0,
                      null,
                      null,
                      null,
                      null,
                      List.of(),
                      T1,
                      T1,
                      null,
                      null));
          ModelInvocation model = builtin(store, tx).lockModelInvocation(id(1L)).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          model = builtin(store, tx).lockModelInvocation(id(1L)).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(model.succeed(response, model.streamCheckpoint(), T1));
          model = builtin(store, tx).lockModelInvocation(id(1L)).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.attachResultEntry(assistantEntryId, T1));
        });
    ToolInvocation first =
        toolInvocation(
            id(10L),
            baseline.threadId(),
            baseline.turnStartEntryId(),
            assistantEntryId,
            0,
            "call-1",
            ToolInvocationStatus.READY,
            T2);
    ToolInvocation second =
        toolInvocation(
            id(11L),
            baseline.threadId(),
            baseline.turnStartEntryId(),
            assistantEntryId,
            1,
            "call-2",
            ToolInvocationStatus.READY,
            T2);

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<Boolean> ascending =
          executor.submit(() -> insertToolBatch(List.of(first, second), ready, start));
      Future<Boolean> descending =
          executor.submit(() -> insertToolBatch(List.of(second, first), ready, start));
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();

      List<Boolean> committed =
          List.of(ascending.get(10, TimeUnit.SECONDS), descending.get(10, TimeUnit.SECONDS));
      assertEquals(1L, committed.stream().filter(Boolean::booleanValue).count());
    }
    assertEquals(
        List.of(0, 1),
        store.transaction(tx -> tx.tools().loadByAssistantEntry(assistantEntryId)).stream()
            .map(ToolInvocation::callIndex)
            .toList());
  }

  private boolean insertToolBatch(
      List<ToolInvocation> invocations, CountDownLatch ready, CountDownLatch start) {
    var order = new ArrayList<Integer>();
    var source =
        new PostgresqlStatementProbe(PostgresqlHarnessStoreFixture.dataSource()) {
          @Override
          PreparedStatement observe(String sql, PreparedStatement statement) {
            if (!sql.startsWith("insert into harness_tool_invocation (")) {
              return statement;
            }
            return wrap(
                PreparedStatement.class,
                (method, args) -> {
                  if (method.getName().startsWith("set")
                      && args.length >= 2
                      && Integer.valueOf(5).equals(args[0])) {
                    order.add((Integer) args[1]);
                  }
                  return invoke(statement, method, args);
                });
          }
        };
    var observed = PostgresqlHarnessStoreFixture.create(source);
    ready.countDown();
    await(start);
    try {
      inTransaction(observed, tx -> tx.tools().insert(invocations));
      assertEquals(List.of(0, 1), order);
      return true;
    } catch (IllegalArgumentException expected) {
      if (expected.getCause() == null) {
        assertTrue(order.isEmpty());
        assertTrue(
            invocations.stream()
                .anyMatch(
                    tool ->
                        ("duplicate tool invocation id " + tool.id()).equals(expected.getMessage())
                            || ("tool invocation callIndex "
                                    + tool.callIndex()
                                    + " already used on assistant entry "
                                    + tool.assistantEntryId())
                                .equals(expected.getMessage())),
            expected::getMessage);
      } else {
        Throwable cause = expected;
        while (cause.getCause() != null) {
          cause = cause.getCause();
        }
        var conflict = assertInstanceOf(PSQLException.class, cause);
        assertEquals("23505", conflict.getSQLState());
        assertTrue(
            List.of("harness_tool_invocation_pkey", "uk_harness_tool_invocation_call_index")
                .contains(conflict.getServerErrorMessage().getConstraint()));
        assertEquals(List.of(0), order);
      }
      return false;
    }
  }

  private boolean lockThreadPair(
      Long firstThreadId, Long secondThreadId, CountDownLatch firstLocks) {
    try {
      store.transaction(
          tx -> {
            tx.threads().lock(firstThreadId).orElseThrow();
            firstLocks.countDown();
            await(firstLocks);
            tx.threads().lock(secondThreadId).orElseThrow();
            return null;
          });
      return true;
    } catch (IllegalStateException expected) {
      return false;
    }
  }

  private Optional<ClaimedWork> claimAfterBarrier(
      UUID token, CountDownLatch ready, CountDownLatch start) {
    ready.countDown();
    await(start);
    return store.transaction(
        tx -> tx.work().claimNext(WorkTargetType.THREAD, token, Duration.ofSeconds(60), null));
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for concurrent test barrier");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }
}
