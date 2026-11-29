package fun.fengwk.kkstudio.platform.harness.store;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.util.UUID;

/** {@link PostgresqlHarnessLocks} 锁阶梯与 Work 目标高水位单调性测试。 */
class PostgresqlHarnessLocksTest {

  private static final String HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static final UUID LOW_THREAD_ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
  private static final UUID MID_THREAD_ID = UUID.fromString("00000000-0000-4000-8000-000000000002");
  private static final UUID HIGH_THREAD_ID =
      UUID.fromString("00000000-0000-4000-8000-000000000003");

  private HarnessStore store;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    store.transaction(
        tx -> {
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootEntryId, sessionId));
          tx.threads()
              .insert(
                  new ThreadState(
                      LOW_THREAD_ID,
                      sessionId,
                      null,
                      rootEntryId,
                      HASH,
                      "low-root",
                      LOW_THREAD_ID,
                      false,
                      ThreadKind.USER,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      StoreTestSupport.T0,
                      StoreTestSupport.T0));
          return null;
        });
  }

  @Test
  void highestLockRankRemainsMonotonicAfterInTreeCommandWriteBack() {
    // 测试意图：持有树锁在 WORK 之后回写 COMMAND 时，highestLockRank 不得回退到 COMMAND 放行后续中阶锁。
    store.transaction(
        tx -> {
          PostgresqlHarnessTransaction pgTx = (PostgresqlHarnessTransaction) tx;
          pgTx.threads().lockTree(LOW_THREAD_ID);
          pgTx.recordThreadLock(LOW_THREAD_ID);
          pgTx.recordWorkLock(new WorkTarget(WorkTargetType.THREAD, HIGH_THREAD_ID));
          pgTx.lockResource(LockKey.command(LOW_THREAD_ID, 1L));

          IllegalStateException violation =
              assertThrows(
                  IllegalStateException.class,
                  () -> pgTx.lockResource(LockKey.driver(MID_THREAD_ID)));
          assertTrue(violation.getMessage().contains("after WORK"));
          return null;
        });
  }

  @Test
  void highestWorkTargetRemainsMonotonicAfterInTreeThreadWorkException() {
    // 测试意图：持有树锁与本树低位 Thread 锁豁免获取低位 THREAD Work 后，highestWorkTarget 仍保持原高位目标。
    store.transaction(
        tx -> {
          PostgresqlHarnessTransaction pgTx = (PostgresqlHarnessTransaction) tx;
          pgTx.threads().lockTree(LOW_THREAD_ID);
          pgTx.recordThreadLock(LOW_THREAD_ID);
          WorkTarget highTarget = new WorkTarget(WorkTargetType.THREAD, HIGH_THREAD_ID);
          WorkTarget lowTarget = new WorkTarget(WorkTargetType.THREAD, LOW_THREAD_ID);
          WorkTarget midTarget = new WorkTarget(WorkTargetType.THREAD, MID_THREAD_ID);

          pgTx.recordWorkLock(highTarget);
          pgTx.recordWorkLock(lowTarget);

          IllegalStateException violation =
              assertThrows(IllegalStateException.class, () -> pgTx.recordWorkLock(midTarget));
          assertTrue(violation.getMessage().contains(HIGH_THREAD_ID.toString()));
          return null;
        });
  }
}
