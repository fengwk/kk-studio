package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessLocks.LockKey;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.UUID;

class InMemoryHarnessLocksTest {

  @Test
  void highestLockRankRemainsMonotonicAfterInTreeCommandWriteBack() {
    // 与 PostgreSQL 的锁记账一致：同树回写 COMMAND 不得放行 WORK 之后的新 DRIVER 锁。
    UUID threadId = TestIds.id(1);
    InMemoryHarnessLocks locks = new InMemoryHarnessLocks(id -> null);
    locks.lockTree(threadId);
    locks.recordThreadLock(threadId);
    locks.recordWorkLock(new WorkTarget(WorkTargetType.THREAD, threadId));
    locks.lock(LockKey.command(threadId, 1));

    IllegalStateException violation =
        assertThrows(IllegalStateException.class, () -> locks.lock(LockKey.driver(TestIds.id(2))));
    assertTrue(violation.getMessage().contains("after WORK"));
  }
}
