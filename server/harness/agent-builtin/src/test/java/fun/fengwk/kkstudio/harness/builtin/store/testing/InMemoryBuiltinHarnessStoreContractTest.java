package fun.fengwk.kkstudio.harness.builtin.store.testing;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.cooldowns;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T5;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.insertChildEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupCooldowns;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;
import java.util.List;

/** 内存 Gateway 与 Store 契约：冷却共享核心快照，model invocation 在语义校验前按原顺序检查行锁。 */
class InMemoryBuiltinHarnessStoreContractTest {

  private InMemoryBuiltinHarnessStore store;
  private final InMemoryModelGateway gateway =
      new InMemoryModelGateway() {
        @Override
        public Admission admit(Execution execution) {
          throw new UnsupportedOperationException("not used by cooldown tests");
        }
      };

  @BeforeEach
  void setUp() {
    store = new InMemoryBuiltinHarnessStore();
  }

  @Test
  void groupCooldownKeyDistinguishesFieldTuplesThatWouldCollideWhenConcatenated() {
    store.setNow(T0);
    Long groupName = id(201);
    long groupVersion = 1L;
    inTransaction(store, tx -> gateway.setGroupVersion(tx, groupName, groupVersion));
    Long firstMember = id(213);
    String firstVariant = "v";
    Long secondMember = id(102);
    String secondVariant = "2:v";

    // typed key 下 freeze A 不得让 B 冷却（避免 key 拼接冲突）。
    freeze(groupName, groupVersion, firstMember, firstVariant, T1);
    assertTrue(cooling(groupName, groupVersion, firstMember, firstVariant));
    assertFalse(cooling(groupName, groupVersion, secondMember, secondVariant));

    freeze(groupName, groupVersion, secondMember, secondVariant, T2);
    store.setNow(T1.plusMillis(500));
    assertFalse(cooling(groupName, groupVersion, firstMember, firstVariant));
    assertTrue(cooling(groupName, groupVersion, secondMember, secondVariant));

    // 两者各自延长到独立 deadline，互不覆盖。
    freeze(groupName, groupVersion, firstMember, firstVariant, T3);
    freeze(groupName, groupVersion, secondMember, secondVariant, T4);
    assertTrue(cooling(groupName, groupVersion, firstMember, firstVariant));
    assertTrue(cooling(groupName, groupVersion, secondMember, secondVariant));

    store.setNow(T3.plusMillis(500));
    assertFalse(cooling(groupName, groupVersion, firstMember, firstVariant));
    assertTrue(cooling(groupName, groupVersion, secondMember, secondVariant));
  }

  @Test
  void cooldownGuardRejectsUseAfterItsTransactionEnds() {
    store.setNow(T0);
    inTransaction(store, tx -> gateway.setGroupVersion(tx, id(201), 7L));
    ModelGroupCooldowns.Guard[] escaped = new ModelGroupCooldowns.Guard[1];

    store.transaction(
        tx -> {
          escaped[0] = cooldowns(tx).lock(id(201), 7L, id(102), "v1").orElseThrow();
          return null;
        });

    assertThrows(IllegalStateException.class, () -> escaped[0].freeze(T1));
  }

  @Test
  void groupCooldownChangesRollBackWithTheSharedCoreSnapshot() {
    store.setNow(T0);
    Long groupName = id(201);
    long groupVersion = 7L;
    inTransaction(store, tx -> gateway.setGroupVersion(tx, groupName, groupVersion));
    freeze(groupName, groupVersion, id(211), "v1", T1);
    freeze(groupName, groupVersion, id(212), "v1", T2);

    RuntimeException failure = new IllegalStateException("rollback");
    assertSame(
        failure,
        assertThrows(
            RuntimeException.class,
            () ->
                store.transaction(
                    tx -> {
                      cooldowns(tx)
                          .lock(groupName, groupVersion, id(211), "v1")
                          .orElseThrow()
                          .freeze(T4);
                      cooldowns(tx)
                          .lock(groupName, groupVersion, id(212), "v1")
                          .orElseThrow()
                          .freeze(T5);
                      throw failure;
                    })));

    // 回滚后保留原 deadline：T2 之后两者都已过期，而不是被失败事务延长到 T4 / T5。
    store.setNow(T2.plusMillis(500));
    assertFalse(cooling(groupName, groupVersion, id(211), "v1"));
    assertFalse(cooling(groupName, groupVersion, id(212), "v1"));
  }

  /** 切换目录版本后，先前版本的结果不能冻结新版本，且版本变化自身也随事务回滚。 */
  @Test
  void staleCooldownWritesAreRejectedAfterGroupVersionChanges() {
    store.setNow(T0);
    inTransaction(store, tx -> gateway.setGroupVersion(tx, id(201), 7L));
    freeze(id(201), 7L, id(102), "v1", T2);
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transaction(
                tx -> {
                  gateway.setGroupVersion(tx, id(201), 8L);
                  throw new IllegalStateException("rollback");
                }));
    assertTrue(cooling(id(201), 7L, id(102), "v1"));
    inTransaction(store, tx -> gateway.setGroupVersion(tx, id(201), 8L));
    freeze(id(201), 7L, id(102), "v1", T5);
    assertFalse(cooling(id(201), 8L, id(102), "v1"));
    freeze(id(201), 8L, id(102), "v1", T3);
    freeze(id(201), 8L, id(102), "v1", T1);
    store.setNow(T2);
    assertTrue(cooling(id(201), 8L, id(102), "v1"));
  }

  @Test
  void insertModelInvocationChecksThreadLockBeforeTurnStart() {
    TurnBaseline baseline = seedTurnBaseline(store);
    ModelInvocation invocation =
        modelInvocation(
            TestIds.id(1),
            baseline.threadId(),
            TestIds.id(999),
            baseline.turnStartEntryId(),
            ModelInvocationStatus.READY,
            null,
            T1);

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                store.transaction(
                    tx -> {
                      builtin(store, tx).insertModelInvocation(invocation);
                      return null;
                    }));

    assertEquals(notLocked("THREAD", "thread:" + baseline.threadId()), failure.getMessage());
  }

  @Test
  void updateModelInvocationChecksModelLockBeforeExistence() {
    TurnBaseline baseline = seedTurnBaseline(store);
    Long missingModelId = TestIds.id(999);
    ModelInvocation invocation =
        modelInvocation(
            missingModelId,
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.turnStartEntryId(),
            ModelInvocationStatus.READY,
            null,
            T1);

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                store.transaction(
                    tx -> {
                      builtin(store, tx).updateModelInvocation(invocation);
                      return null;
                    }));

    assertEquals(notLocked("DRIVER", "driver:" + missingModelId), failure.getMessage());
  }

  @Test
  void deleteModelInvocationChecksLockThenProtectsChildBeyondFirstPage() {
    TurnBaseline baseline = seedTurnBaseline(store);
    // root、turn start、997 条旁支和 user 恰好填满首页。
    inTransaction(
        store,
        tx -> {
          for (int i = 0; i < 997; i++) {
            tx.entries()
                .insert(
                    new Entry(
                        tx.nextId(),
                        baseline.sessionId(),
                        baseline.turnStartEntryId(),
                        userMessagePayload(),
                        T1));
          }
        });
    Long userEntryId =
        insertChildEntry(
            store, baseline.sessionId(), baseline.turnStartEntryId(), userMessagePayload());
    Long assistantEntryId =
        insertChildEntry(store, baseline.sessionId(), userEntryId, assistantPayload("call-1"));
    Long modelId = TestIds.id(1);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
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
        });
    inTransaction(
        store,
        tx ->
            tx.tools()
                .insert(
                    List.of(
                        toolInvocation(
                            TestIds.id(10),
                            baseline.threadId(),
                            baseline.turnStartEntryId(),
                            assistantEntryId,
                            0,
                            "call-1",
                            ToolInvocationStatus.READY,
                            T2))));

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> inTransaction(store, tx -> builtin(store, tx).deleteModelInvocation(modelId)));

    assertEquals(notLocked("DRIVER", "driver:" + modelId), failure.getMessage());
    inTransaction(
        store,
        tx -> {
          var models = builtin(store, tx);
          models.lockModelInvocation(modelId);
          assertThrows(IllegalArgumentException.class, () -> models.deleteModelInvocation(modelId));
          assertTrue(models.findModelInvocation(modelId).isPresent());
          assertTrue(tx.tools().lock(id(10)).isPresent());
          tx.tools().deleteByIds(List.of(id(10)));
        });
    inTransaction(
        store,
        tx -> {
          var models = builtin(store, tx);
          models.lockModelInvocation(modelId);
          models.deleteModelInvocation(modelId);
          assertTrue(models.findModelInvocation(modelId).isEmpty());
        });
  }

  @Test
  void insertModelInvocationDuplicateIdKeepsCanonicalMessage() {
    TurnBaseline baseline = seedTurnBaseline(store);
    ModelInvocation invocation =
        modelInvocation(
            TestIds.id(1),
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.turnStartEntryId(),
            ModelInvocationStatus.READY,
            null,
            T1);

    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          builtin(store, tx).insertModelInvocation(invocation);
          IllegalArgumentException failure =
              assertThrows(
                  IllegalArgumentException.class,
                  () -> builtin(store, tx).insertModelInvocation(invocation));
          assertEquals("duplicate model invocation id " + invocation.id(), failure.getMessage());
        });
  }

  @Test
  void modelInvocationTimestampPrecisionUsesCoreMessage() {
    TurnBaseline baseline = seedTurnBaseline(store);
    ModelInvocation canonical =
        modelInvocation(
            TestIds.id(1),
            baseline.threadId(),
            baseline.turnStartEntryId(),
            baseline.turnStartEntryId(),
            ModelInvocationStatus.READY,
            null,
            T1);
    ModelInvocation nonCanonical =
        new ModelInvocation(
            canonical.id(),
            canonical.threadId(),
            canonical.turnStartEntryId(),
            canonical.requestHeadEntryId(),
            canonical.requestSpec(),
            canonical.status(),
            canonical.attempt(),
            canonical.streamCheckpoint(),
            canonical.result(),
            canonical.error(),
            canonical.resultEntryId(),
            canonical.failedAttempts(),
            canonical.createdAt().plusNanos(1),
            canonical.updatedAt().plusNanos(1),
            null,
            null);

    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                store.transaction(
                    tx -> {
                      builtin(store, tx).insertModelInvocation(nonCanonical);
                      return null;
                    }));

    assertEquals("durable timestamps must use millisecond precision", failure.getMessage());
  }

  private void freeze(
      Long groupName,
      long groupVersion,
      Long memberModelName,
      String memberVariant,
      Instant cooldownUntil) {
    inTransaction(
        store,
        tx ->
            cooldowns(tx)
                .lock(groupName, groupVersion, memberModelName, memberVariant)
                .orElseThrow()
                .freeze(cooldownUntil));
  }

  private boolean cooling(
      Long groupName, long groupVersion, Long memberModelName, String memberVariant) {
    return store.transaction(
        tx -> cooldowns(tx).isCooling(groupName, groupVersion, memberModelName, memberVariant));
  }

  private static String notLocked(String rank, String key) {
    return "LockKey[rank="
        + rank
        + ", key="
        + key
        + ", ownerThreadId=null] is not locked in this transaction";
  }
}
