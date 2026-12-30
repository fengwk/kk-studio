package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionIdentity;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitConfirmer;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitJournal;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitJournalException;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitJournalRecord;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitJournalSnapshot;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitJournalStage;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionLifecycle;
import fun.fengwk.kkstudio.harness.runtime.execution.MemoryExecutionExitJournal;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionDrain;
import fun.fengwk.kkstudio.harness.spi.execution.LocalExecutionHandle;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** 物理生命周期端口的定向行为：PREPARED 先于登记、失权正常返回、精确对账、排空与锁保留。 */
class ExecutionLifecycleTest {

  private static final Clock CLOCK = Clock.fixed(T0, ZoneOffset.UTC);

  private InMemoryHarnessStore store;
  private HarnessRuntimeTestSupport.Baseline baseline;
  private MemoryExecutionExitJournal journal;
  private ExecutionLifecycle lifecycle;
  private long sequence;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.useClock(store, CLOCK);
    baseline = HarnessRuntimeTestSupport.seedBaseline(store);
    journal = new MemoryExecutionExitJournal();
    lifecycle =
        new ExecutionLifecycle(
            store,
            journal,
            new ExecutionExitConfirmer(
                store,
                journal,
                CLOCK,
                () ->
                    new DriverRegistry(
                        new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))));
    lifecycle.start();
  }

  @Test
  void preparedIsDurableBeforeRegistrationAndProvenExitSettles() {
    ExecutionIdentity identity = identity();
    List<Long> prepared = new ArrayList<>();
    LocalExecutionHandle handle =
        lifecycle.begin(
            identity,
            () -> {
              ExecutionExitJournalRecord record = journal.loadAll().records().get(0);
              assertEquals(ExecutionExitJournalStage.PREPARED, record.stage());
              assertNull(record.targetState());
              prepared.add(record.executionId());
              return register(identity);
            });

    assertTrue(handle.registered());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertEquals(List.of(identity.executionId()), prepared);

    handle.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertTrue(journal.loadAll().records().isEmpty());
    assertEquals(ExecutionExitState.STUDIO_EXITED, stored(identity).state());
    assertEquals(new LocalExecutionDrain(List.of(), false), lifecycle.awaitDrain(Duration.ZERO));
  }

  @Test
  void registrationReturningNullIsNormalLostOwnershipAndCleansPreparedAfterResources() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> null);

    assertFalse(handle.registered());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isEmpty());
    // 资源尚未释放：PREPARED 必须还在，供崩溃恢复识别。
    assertEquals(1, journal.loadAll().records().size());

    handle.provenExit(ExecutionExitState.NOT_STARTED);
    assertTrue(journal.loadAll().records().isEmpty());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isEmpty());
  }

  @Test
  void registrationFailureAfterCommitReconcilesUnderThreadLockAndConfirmsNotStarted() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle =
        lifecycle.begin(
            identity,
            () -> {
              register(identity);
              throw new IllegalStateException("commit result unknown");
            });

    assertFalse(handle.registered());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isPresent());
    handle.provenExit(ExecutionExitState.NOT_STARTED);
    assertEquals(ExecutionExitState.NOT_STARTED, stored(identity).state());
    assertTrue(journal.loadAll().records().isEmpty());
  }

  @Test
  void registrationFailureWithoutFactKeepsPreparedUntilNotStarted() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle =
        lifecycle.begin(
            identity,
            () -> {
              throw new IllegalStateException("database unavailable");
            });

    assertFalse(handle.registered());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isEmpty());
    assertEquals(1, journal.loadAll().records().size());

    handle.provenExit(ExecutionExitState.NOT_STARTED);
    assertTrue(journal.loadAll().records().isEmpty());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isEmpty());
  }

  @Test
  void duplicateExecutionIdCannotReplaceTheActivePhysicalHandle() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle first = lifecycle.begin(identity, () -> register(identity));

    assertThrows(
        IllegalStateException.class, () -> lifecycle.begin(identity, () -> register(identity)));
    assertEquals(1, journal.loadAll().records().size());

    first.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertTrue(journal.loadAll().records().isEmpty());
    assertEquals(new LocalExecutionDrain(List.of(), false), lifecycle.awaitDrain(Duration.ZERO));
  }

  @Test
  void waitingUsesAMonotonicDeadlineAndLeavesTheBodyToItsOwner() throws Exception {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));
    CountDownLatch attached = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    Thread body =
        Thread.ofPlatform()
            .name("physically-running-body")
            .start(
                () -> {
                  if (handle.attachBody(Thread.currentThread())) {
                    attached.countDown();
                    try {
                      Thread.sleep(30_000);
                    } catch (InterruptedException error) {
                      interrupted.countDown();
                    }
                  }
                });
    assertTrue(attached.await(5, TimeUnit.SECONDS));

    long startedAt = System.nanoTime();
    LocalExecutionDrain drain = lifecycle.awaitDrain(Duration.ofMillis(50));
    long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

    assertEquals(new LocalExecutionDrain(List.of(identity.executionId()), false), drain);
    // 物理等待只能由单调时钟与有界超时决定，不得被固定的业务 Clock 卡住。
    assertTrue(elapsedMillis >= 40, "wait returned before its deadline: " + elapsedMillis);
    assertTrue(elapsedMillis < 10_000, "wait ignored its bounded timeout: " + elapsedMillis);
    // 中断由放弃所有权之后的持有者发起；生命周期自行中断会让 body 把中断当成任务结果提交。
    assertEquals(1, interrupted.getCount());

    handle.requestCancel();
    assertTrue(interrupted.await(5, TimeUnit.SECONDS));
    body.join(5_000);
    handle.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertEquals(new LocalExecutionDrain(List.of(), false), lifecycle.awaitDrain(Duration.ZERO));
    assertEquals(ExecutionExitState.STUDIO_EXITED, stored(identity).state());
  }

  @Test
  void beginRequiresStartOnceAndWaitingStopsAcceptance() {
    ExecutionLifecycle fresh =
        new ExecutionLifecycle(
            store,
            journal,
            new ExecutionExitConfirmer(
                store,
                journal,
                CLOCK,
                () ->
                    new DriverRegistry(
                        new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))));
    ExecutionIdentity identity = identity();
    assertThrows(IllegalStateException.class, () -> fresh.begin(identity, () -> null));
    assertTrue(journal.loadAll().records().isEmpty());

    fresh.start();
    assertThrows(IllegalStateException.class, fresh::start);
    LocalExecutionHandle handle = fresh.begin(identity, () -> null);
    handle.provenExit(ExecutionExitState.NOT_STARTED);

    fresh.awaitDrain(Duration.ZERO);
    assertThrows(IllegalStateException.class, () -> fresh.begin(identity(), () -> null));
  }

  @Test
  void beginRejectsExecutionsWithoutLocalPhysicalLifecycle() {
    EnvironmentId environmentId = new EnvironmentId(TestIds.id(8000));
    int index = 0;
    for (ExecutionExitKind rejected :
        List.of(
            ExecutionExitKind.REMOTE, ExecutionExitKind.LOCAL_EXECUTION, ExecutionExitKind.JOB)) {
      ExecutionIdentity identity =
          ExecutionExitFixtures.identity(
              TestIds.id(4000 + index),
              baseline.threadId(),
              null,
              TestIds.id(5000 + index),
              1,
              TestIds.key(6000 + index),
              rejected,
              rejected == ExecutionExitKind.REMOTE ? TestIds.id(7000 + index) : null,
              environmentId,
              null);
      assertThrows(IllegalArgumentException.class, () -> lifecycle.begin(identity, () -> null));
      index++;
    }
    assertTrue(journal.loadAll().records().isEmpty());
  }

  @Test
  void closeWithActivePhysicalHandleRetainsTheJournalLock() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));

    lifecycle.close();
    assertEquals(1, journal.holdRequests());

    handle.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertTrue(journal.loadAll().records().isEmpty());
  }

  @Test
  void exitNotProvenKeepsPreparedAndUnconfirmedFactUntilRestartRecovery() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));

    handle.exitNotProven();
    assertEquals(1, journal.loadAll().records().size());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertEquals(1, journal.holdRequests());

    // 结束方法幂等：第一次无法证明后不能被后来的证明覆盖。
    handle.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertFalse(journal.loadAll().records().isEmpty());
  }

  @Test
  void cancelBeforeAttachIsRememberedAndRefusesTheBody() {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));

    handle.requestCancel();

    assertFalse(handle.attachBody(Thread.currentThread()));
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertEquals(1, journal.loadAll().records().size());

    handle.provenExit(ExecutionExitState.NOT_STARTED);
    assertEquals(ExecutionExitState.NOT_STARTED, stored(identity).state());
    assertTrue(journal.loadAll().records().isEmpty());
  }

  /** 执行体在 detach 之后还要用数据库确认退出，迟到的中断会让确认失败。 */
  @Test
  void detachReturnsOnlyAfterAPendingCancelHasInterruptedTheBody() throws Exception {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));
    var detaching = new Thread(handle::detachBody);
    var interruptedBeforeDetach = new AtomicBoolean();
    var body =
        new Thread() {
          @Override
          public void interrupt() {
            detaching.start();
            while (detaching.getState() != Thread.State.BLOCKED && detaching.isAlive()) {
              Thread.onSpinWait();
            }
            interruptedBeforeDetach.set(detaching.isAlive());
          }
        };
    assertTrue(handle.attachBody(body));

    handle.requestCancel();
    detaching.join();

    assertTrue(interruptedBeforeDetach.get());
    handle.provenExit(ExecutionExitState.STUDIO_EXITED);
  }

  @Test
  void bodyAttachIsRefusedWhenNotRegisteredOrAlreadySettled() {
    LocalExecutionHandle absent = lifecycle.begin(identity(), () -> null);
    assertFalse(absent.attachBody(Thread.currentThread()));
    absent.provenExit(ExecutionExitState.NOT_STARTED);

    ExecutionIdentity identity = identity();
    LocalExecutionHandle settled = lifecycle.begin(identity, () -> register(identity));
    assertTrue(settled.attachBody(Thread.currentThread()));
    settled.detachBody();
    settled.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertFalse(settled.attachBody(Thread.currentThread()));
  }

  @Test
  void provenExitRefusesWhileTheAttachedBodyIsStillAlive() throws Exception {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread body =
        Thread.ofPlatform()
            .name("still-running-body")
            .start(
                () -> {
                  assertTrue(handle.attachBody(Thread.currentThread()));
                  running.countDown();
                  try {
                    release.await();
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                  }
                });
    try {
      assertTrue(running.await(5, TimeUnit.SECONDS));

      assertThrows(
          IllegalStateException.class, () -> handle.provenExit(ExecutionExitState.STUDIO_EXITED));
      assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
      assertEquals(1, journal.loadAll().records().size());

      handle.detachBody();
      handle.provenExit(ExecutionExitState.STUDIO_EXITED);
      assertEquals(ExecutionExitState.STUDIO_EXITED, stored(identity).state());
    } finally {
      release.countDown();
      assertTrue(body.join(Duration.ofSeconds(5)));
    }
  }

  @Test
  void exitNotProvenKeepsALiveBodyInThePhysicalSetUntilItEnds() throws Exception {
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));
    CountDownLatch running = new CountDownLatch(1);
    Thread body =
        Thread.ofPlatform()
            .name("unproven-live-body")
            .start(
                () -> {
                  assertTrue(handle.attachBody(Thread.currentThread()));
                  running.countDown();
                  try {
                    Thread.sleep(30_000);
                  } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                  }
                });
    assertTrue(running.await(5, TimeUnit.SECONDS));

    handle.exitNotProven();
    assertEquals(1, journal.loadAll().records().size());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertTrue(journal.holdRequests() >= 1);

    // body 仍存活：物理句柄不能被移除，排空必须报告未结束。
    LocalExecutionDrain liveDrain = lifecycle.awaitDrain(Duration.ZERO);
    assertEquals(List.of(identity.executionId()), liveDrain.unfinishedExecutionIds());
    assertTrue(liveDrain.retainsJournalLock());

    handle.requestCancel();
    body.join(5_000);
    handle.exitNotProven();
    LocalExecutionDrain endedDrain = lifecycle.awaitDrain(Duration.ZERO);
    assertTrue(endedDrain.unfinishedExecutionIds().isEmpty());
    assertTrue(endedDrain.retainsJournalLock());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
  }

  @Test
  void registrationIdentityMismatchKeepsThePhysicalHandleAndJournalLock() {
    ExecutionIdentity identity = identity();

    IllegalStateException mismatch =
        assertThrows(
            IllegalStateException.class,
            () ->
                lifecycle.begin(
                    identity, () -> registerWithInvocation(identity, TestIds.id(4000))));

    assertTrue(mismatch.getMessage().contains("does not match"));
    assertEquals(1, journal.loadAll().records().size());
    assertTrue(journal.holdRequests() >= 1);
    LocalExecutionDrain drain = lifecycle.awaitDrain(Duration.ZERO);
    assertEquals(List.of(identity.executionId()), drain.unfinishedExecutionIds());
    assertTrue(drain.retainsJournalLock());
  }

  @Test
  void preparedWriteFailureDoesNotRegisterOrFabricateAFact() {
    // PREPARED 都写不下去时不能登记或进入 body；物理句柄必须释放，后续同 ID 仍可重新开始。
    MemoryExecutionExitJournal delegate = new MemoryExecutionExitJournal();
    FailingWriteJournal failingJournal = new FailingWriteJournal(delegate);
    ExecutionLifecycle isolated =
        new ExecutionLifecycle(
            store,
            failingJournal,
            new ExecutionExitConfirmer(
                store,
                failingJournal,
                CLOCK,
                () ->
                    new DriverRegistry(
                        new FakeAgentDriver("fake"), new FakeAgentDriver("builtin"))));
    isolated.start();
    ExecutionIdentity identity = identity();
    AtomicInteger registrations = new AtomicInteger();
    store.resetTransactionCount();

    ExecutionExitJournalException failure =
        assertThrows(
            ExecutionExitJournalException.class,
            () ->
                isolated.begin(
                    identity,
                    () -> {
                      registrations.incrementAndGet();
                      return register(identity);
                    }));

    assertTrue(failure.getCause() instanceof IOException);
    assertEquals(0, registrations.get());
    assertEquals(0, store.transactionCount());
    assertTrue(delegate.loadAll().records().isEmpty());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isEmpty());
    assertEquals(0, delegate.holdRequests());

    LocalExecutionHandle recovered = isolated.begin(identity, () -> register(identity));
    assertTrue(recovered.registered());
    recovered.provenExit(ExecutionExitState.STUDIO_EXITED);
    assertEquals(ExecutionExitState.STUDIO_EXITED, stored(identity).state());
    assertEquals(new LocalExecutionDrain(List.of(), false), isolated.awaitDrain(Duration.ZERO));
  }

  @Test
  void uncertainRegistrationWithFailedLookupKeepsPreparedAndLock() {
    // 登记事务可能已提交，锁内 lookup 又失败：不能猜测 NOT_STARTED，PREPARED 与目录锁必须保留。
    ExecutionIdentity identity = identity();
    AtomicInteger transactions = new AtomicInteger();
    store.beforeTransaction =
        () -> {
          if (transactions.incrementAndGet() == 2) {
            throw new IllegalStateException("lookup unavailable");
          }
        };
    LocalExecutionHandle handle;
    try {
      handle =
          lifecycle.begin(
              identity,
              () -> {
                register(identity);
                throw new IllegalStateException("commit result unknown");
              });
    } finally {
      store.beforeTransaction = null;
    }

    assertFalse(handle.registered());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isPresent());
    assertFalse(handle.attachBody(Thread.currentThread()));
    assertEquals(1, journal.loadAll().records().size());

    handle.provenExit(ExecutionExitState.NOT_STARTED);

    assertTrue(journal.holdRequests() >= 1);
    assertEquals(
        ExecutionExitJournalStage.PREPARED, journal.loadAll().records().getFirst().stage());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    LocalExecutionDrain drain = lifecycle.awaitDrain(Duration.ZERO);
    assertTrue(drain.unfinishedExecutionIds().isEmpty());
    assertTrue(drain.retainsJournalLock());
  }

  @Test
  void identityConflictAfterUncertainRegistrationKeepsPreparedAndLock() {
    // 同一 executionId 已被其他 owner/attempt 登记：不确定结果不能确认或删除他人事实。
    ExecutionIdentity identity = identity();
    registerConflicting(identity);
    LocalExecutionHandle handle =
        lifecycle.begin(
            identity,
            () -> {
              throw new IllegalStateException("commit result unknown");
            });

    assertFalse(handle.registered());
    assertTrue(store.transaction(tx -> tx.exits().find(identity.executionId())).isPresent());
    assertFalse(handle.attachBody(Thread.currentThread()));
    assertEquals(1, journal.loadAll().records().size());

    handle.provenExit(ExecutionExitState.NOT_STARTED);

    assertTrue(journal.holdRequests() >= 1);
    assertEquals(
        ExecutionExitJournalStage.PREPARED, journal.loadAll().records().getFirst().stage());
    assertEquals(ExecutionExitState.UNCONFIRMED, stored(identity).state());
    assertEquals(identity.attempt() + 1, stored(identity).attempt());
    LocalExecutionDrain drain = lifecycle.awaitDrain(Duration.ZERO);
    assertTrue(drain.unfinishedExecutionIds().isEmpty());
    assertTrue(drain.retainsJournalLock());
  }

  @Test
  void interruptedWaitKeepsThePhysicalHandle() throws Exception {
    // 等待被中断时必须返回真实未完成 ID 并保留物理句柄，不能把 active 清空，也不能替持有者取消执行。
    ExecutionIdentity identity = identity();
    LocalExecutionHandle handle = lifecycle.begin(identity, () -> register(identity));
    AtomicReference<LocalExecutionDrain> result = new AtomicReference<>();
    Thread drainThread =
        Thread.ofPlatform()
            .name("interrupted-drain")
            .start(() -> result.set(lifecycle.awaitDrain(Duration.ofSeconds(30))));
    try {
      for (int i = 0; i < 500 && drainThread.getState() != Thread.State.TIMED_WAITING; i++) {
        Thread.sleep(10);
      }
      assertEquals(Thread.State.TIMED_WAITING, drainThread.getState());
      drainThread.interrupt();
      drainThread.join(5_000);
      assertFalse(drainThread.isAlive());
    } finally {
      if (drainThread.isAlive()) {
        drainThread.interrupt();
        drainThread.join(5_000);
      }
    }

    LocalExecutionDrain drain = result.get();
    assertNotNull(drain);
    assertEquals(new LocalExecutionDrain(List.of(identity.executionId()), false), drain);
    assertEquals(
        List.of(identity.executionId()),
        lifecycle.awaitDrain(Duration.ZERO).unfinishedExecutionIds());
    assertTrue(handle.attachBody(Thread.currentThread()));
    handle.detachBody();

    handle.provenExit(ExecutionExitState.NOT_STARTED);
    assertTrue(lifecycle.awaitDrain(Duration.ZERO).unfinishedExecutionIds().isEmpty());
    assertTrue(journal.loadAll().records().isEmpty());
    assertEquals(ExecutionExitState.NOT_STARTED, stored(identity).state());
  }

  private ExecutionIdentity identity() {
    sequence++;
    return ExecutionExitFixtures.localIdentity(
        TestIds.id(1000 + sequence),
        baseline.threadId(),
        TestIds.id(2000 + sequence),
        1,
        TestIds.key(3000 + sequence),
        ExecutionExitKind.TOOL);
  }

  private ExecutionExitFact register(ExecutionIdentity identity) {
    return registerWithInvocation(identity, identity.invocationId());
  }

  private ExecutionExitFact registerWithInvocation(ExecutionIdentity identity, Long invocationId) {
    return store.transaction(
        tx -> {
          tx.threads().lock(identity.threadId());
          return tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      identity.executionId(),
                      identity.threadId(),
                      invocationId,
                      identity.attempt(),
                      identity.ownerLeaseToken(),
                      identity.kind(),
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      Instant.ofEpochMilli(T0.toEpochMilli()),
                      null,
                      null));
        });
  }

  private ExecutionExitFact registerConflicting(ExecutionIdentity identity) {
    return store.transaction(
        tx -> {
          tx.threads().lock(identity.threadId());
          return tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      identity.executionId(),
                      identity.threadId(),
                      identity.invocationId(),
                      identity.attempt() + 1,
                      UUID.randomUUID(),
                      identity.kind(),
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      Instant.ofEpochMilli(T0.toEpochMilli()),
                      null,
                      null));
        });
  }

  private ExecutionExitFact stored(ExecutionIdentity identity) {
    return store.transaction(tx -> tx.exits().find(identity.executionId())).orElseThrow();
  }

  /** PREPARED 落盘失败的最小注入：第一次写抛携带 IOException 的运行异常。 */
  private static final class FailingWriteJournal implements ExecutionExitJournal {

    private final ExecutionExitJournal delegate;
    private boolean failNextWrite = true;

    private FailingWriteJournal(ExecutionExitJournal delegate) {
      this.delegate = delegate;
    }

    @Override
    public ExecutionExitJournalRecord write(ExecutionExitJournalRecord record) {
      if (failNextWrite) {
        failNextWrite = false;
        throw new ExecutionExitJournalException(
            "cannot persist prepared record", new IOException());
      }
      return delegate.write(record);
    }

    @Override
    public void delete(Long executionId) {
      delegate.delete(executionId);
    }

    @Override
    public ExecutionExitJournalSnapshot loadAll() {
      return delegate.loadAll();
    }

    @Override
    public void holdUntilProcessExit() {
      delegate.holdUntilProcessExit();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }
}
