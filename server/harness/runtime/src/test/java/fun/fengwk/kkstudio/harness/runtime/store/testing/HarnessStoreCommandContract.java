package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.notificationCommand;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.notificationEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.turnStartEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.withCancelledAt;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.withConsumedTurnStart;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobCancelReason;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadInputDemand;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Command mailbox 约束：唯一 key、queued 顺序、terminal marker 与不可变身份。 */
public abstract class HarnessStoreCommandContract {

  private HarnessStore store;
  private Baseline baseline;

  @BeforeEach
  void setUp() {
    store = createStore();
    baseline = seedThreadBaseline(store);
  }

  protected abstract HarnessStore createStore();

  @Test
  void loadQueuedCommandsReturnsOnlyQueuedCommandsSortedBySequence() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 2, TestIds.key(1)),
                      command(baseline.threadId(), 1, TestIds.key(2))));
        });
    List<ThreadCommand> queued =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return tx.commands().loadQueued(baseline.threadId());
            });
    // 按 sequence 升序：sequence=1 在前，sequence=2 在后
    assertEquals(
        List.of(
            command(baseline.threadId(), 1, TestIds.key(2)),
            command(baseline.threadId(), 2, TestIds.key(1))),
        queued);
  }

  @Test
  void commandTimestampsRejectSubMillisecondPrecision() {
    ThreadCommand canonical = command(baseline.threadId(), 1, TestIds.key(1));
    ThreadCommand command =
        new ThreadCommand(
            canonical.threadId(),
            canonical.sequence(),
            canonical.payload(),
            canonical.idempotencyKey(),
            canonical.requestHash(),
            canonical.appliedEntryId(),
            canonical.stopRequestId(),
            canonical.cancelledAt(),
            canonical.createdAt().plusNanos(1));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId()).orElseThrow();
                  tx.commands().insert(List.of(command));
                }));
  }

  @Test
  void queuedCommandsOfOtherThreadsAreNotLoaded() {
    Long otherThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.threadState(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          "sibling",
                          false,
                          1,
                          0,
                          T1,
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    assertTrue(
        store.<Boolean>transaction(
            tx -> {
              tx.threads().lock(otherThreadId);
              return tx.commands().loadQueued(otherThreadId).isEmpty();
            }));
  }

  @Test
  void appliedOrCancelledCommandsDropOutOfQueuedLoad() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(baseline.threadId(), 2, TestIds.key(2))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          List<ThreadCommand> queued = tx.commands().loadQueued(baseline.threadId());
          tx.commands()
              .update(
                  List.of(
                      withConsumedTurnStart(queued.get(0), turnStartEntryId),
                      withCancelledAt(queued.get(1), TestIds.key(1), T2)));
        });
    assertTrue(
        store.<Boolean>transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return tx.commands().loadQueued(baseline.threadId()).isEmpty();
            }));
    assertEquals(
        ThreadCommandState.APPLIED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                        .orElseThrow())
            .state());
    assertEquals(
        ThreadCommandState.CANCELLED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(baseline.threadId(), TestIds.key(2))
                        .orElseThrow())
            .state());
    ThreadCommand cancelled =
        store.transaction(
            tx ->
                tx.commands()
                    .findByIdempotencyKey(baseline.threadId(), TestIds.key(2))
                    .orElseThrow());
    // stopRequestId 回单原样持久化（PostgreSQL stop_request_id 列映射）。
    assertEquals(TestIds.key(1), cancelled.stopRequestId());
    assertEquals(T2, cancelled.cancelledAt());
  }

  @Test
  void duplicateThreadSequenceIsRejected() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(2))));
                }));
  }

  @Test
  void duplicateIdempotencyKeyIsRejected() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  tx.commands().insert(List.of(command(baseline.threadId(), 2, TestIds.key(1))));
                }));
  }

  @Test
  void sameIdempotencyKeyOnDifferentThreadsIsAllowed() {
    Long otherThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.threadState(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          "sibling",
                          false,
                          1,
                          0,
                          T1,
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.threads().lock(otherThreadId);
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(otherThreadId, 1, TestIds.key(1))));
        });
    assertTrue(
        store
            .transaction(tx -> tx.commands().findByIdempotencyKey(otherThreadId, TestIds.key(1)))
            .isPresent());
  }

  @Test
  void findCommandByIdempotencyKeyScopesByThread() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    assertTrue(
        store
            .transaction(
                tx -> tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(1)))
            .isPresent());
    assertTrue(
        store
            .transaction(
                tx -> tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(999)))
            .isEmpty());
    assertTrue(
        store
            .transaction(tx -> tx.commands().findByIdempotencyKey(TestIds.id(999), TestIds.key(1)))
            .isEmpty());
  }

  @Test
  void updateCommandsRequiresLockFromLoadQueuedCommands() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  ThreadCommand stored =
                      tx.commands()
                          .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                          .orElseThrow();
                  tx.commands().update(List.of(withConsumedTurnStart(stored, TestIds.id(77))));
                }));
  }

  @Test
  void updateCommandsRejectsIdentityChanges() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    ThreadCommand stored =
        store.transaction(
            tx ->
                tx.commands()
                    .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                    .orElseThrow());
    List<ThreadCommand> forged =
        Arrays.asList(
            new ThreadCommand(
                TestIds.id(999), // for threadId must match stored
                stored.sequence(),
                stored.payload(),
                stored.idempotencyKey(),
                stored.requestHash(),
                null,
                null,
                null,
                stored.createdAt()),
            new ThreadCommand(
                stored.threadId(),
                stored.sequence() + 1,
                stored.payload(),
                stored.idempotencyKey(),
                stored.requestHash(),
                null,
                null,
                null,
                stored.createdAt()),
            new ThreadCommand(
                stored.threadId(),
                stored.sequence(),
                stored.payload(),
                TestIds.key(888), // different idempotencyKey
                stored.requestHash(),
                null,
                null,
                null,
                stored.createdAt()),
            new ThreadCommand(
                stored.threadId(),
                stored.sequence(),
                stored.payload(),
                stored.idempotencyKey(),
                stored.requestHash(),
                null,
                null,
                null,
                stored.createdAt(),
                null,
                CommandKeyKind.SUBAGENT_INPUT),
            new ThreadCommand(
                stored.threadId(),
                stored.sequence(),
                new UserMessageCommandPayload(
                    new AgentMessage(
                        AgentMessageRole.USER, List.of(new TextMessageContent("other message")))),
                stored.idempotencyKey(),
                ThreadCommandPayloadJsonCodec.requestHash(
                    new UserMessageCommandPayload(
                        new AgentMessage(
                            AgentMessageRole.USER,
                            List.of(new TextMessageContent("other message"))))),
                null,
                null,
                null,
                stored.createdAt()),
            new ThreadCommand(
                stored.threadId(),
                stored.sequence(),
                stored.payload(),
                stored.idempotencyKey(),
                stored.requestHash(),
                null,
                null,
                null,
                T1));
    for (ThreadCommand forgedRow : forged) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              inTransaction(
                  store,
                  tx -> {
                    tx.threads().lock(baseline.threadId());
                    tx.commands().loadQueued(baseline.threadId());
                    tx.commands().update(List.of(forgedRow));
                  }),
          "expected identity rejection for " + forgedRow);
    }
  }

  @Test
  void insertThenUpdateInTheSameTransactionIsAllowed() {
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
          ThreadCommand inserted =
              tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(1)).orElseThrow();
          tx.commands().update(List.of(withCancelledAt(inserted, TestIds.key(1), T2)));
          return null;
        });
    assertEquals(
        ThreadCommandState.CANCELLED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                        .orElseThrow())
            .state());
  }

  @Test
  void insertCommandsRejectsNullElements() {
    assertThrows(
        NullPointerException.class, () -> inTransaction(store, tx -> tx.commands().insert(null)));
    assertThrows(
        NullPointerException.class,
        () ->
            inTransaction(
                store,
                tx ->
                    tx.commands()
                        .insert(
                            Arrays.asList(command(baseline.threadId(), 1, TestIds.key(1)), null))));
  }

  @Test
  void insertCommandsIsIsolatedFromLaterInputChanges() {
    Long threadId = baseline.threadId();
    ThreadCommand original = command(threadId, 1, TestIds.key(1));
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          var input = new ArrayList<>(List.of(original));
          tx.commands().insert(input);
          input.clear();
          input.add(command(threadId, 2, TestIds.key(2)));
        });
    assertEquals(
        List.of(original),
        store.transaction(
            tx -> {
              tx.threads().lock(threadId).orElseThrow();
              return tx.commands().loadQueued(threadId);
            }));
  }

  @Test
  void loadQueuedCommandsReturnsAnImmutableList() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    List<ThreadCommand> queued =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return tx.commands().loadQueued(baseline.threadId());
            });
    assertThrows(
        UnsupportedOperationException.class,
        () -> queued.add(command(baseline.threadId(), 9, TestIds.key(9))));
  }

  @Test
  void insertCommandsRequiresExistingThread() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> tx.commands().insert(List.of(command(TestIds.id(999), 1, TestIds.key(1))))));
  }

  @Test
  void findCommandLocatesExactlyTheThreadScopedSequence() {
    // 测试意图：验证 findCommand 按 (threadId, sequence) 直接定位单条 Command：命中该 Thread 的唯一 sequence，
    // 另一 Thread 的同 sequence 与不存在的 sequence 均返回 empty；离开 QUEUED（已消费或已取消）后行仍可被读到。
    Baseline other = seedThreadBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(baseline.threadId(), 2, TestIds.key(2))));
        });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(other.threadId());
          tx.commands().insert(List.of(command(other.threadId(), 1, TestIds.key(3))));
        });

    store.transaction(
        tx -> {
          ThreadCommand first = tx.commands().find(baseline.threadId(), 1).orElseThrow();
          assertEquals(1L, first.sequence());
          assertEquals(TestIds.key(1), first.idempotencyKey());
          ThreadCommand second = tx.commands().find(baseline.threadId(), 2).orElseThrow();
          assertEquals(TestIds.key(2), second.idempotencyKey());
          // 同名 sequence 在另一 Thread 上是不同行
          assertEquals(
              TestIds.key(3),
              tx.commands().find(other.threadId(), 1).orElseThrow().idempotencyKey());
          // 不存在的 sequence 与不存在的 Thread 都返回 empty
          assertTrue(tx.commands().find(baseline.threadId(), 99).isEmpty());
          assertTrue(tx.commands().find(TestIds.id(999), 1).isEmpty());
          return null;
        });

    // 终态 marker 之后仍然可直接按 PK 读到 durable 行（findCommand 不做 queued 过滤）
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
          tx.commands().update(List.of(withCancelledAt(queued, TestIds.key(7), T2)));
          return null;
        });
    store.transaction(
        tx -> {
          assertEquals(
              ThreadCommandState.CANCELLED,
              tx.commands().find(baseline.threadId(), 1).orElseThrow().state());
          return null;
        });
  }

  @Test
  void commandLockRankExceptionRequiresTheSameExecutionTree() {
    // 测试意图：验证 COMMAND 的锁阶梯例外严格限定在同一执行树内——在已获取高阶 WORK 锁之后回退写 COMMAND 时，
    // 只有该 COMMAND 所属 Thread 落在已持有的树锁内才被允许；仅仅持有另一棵树的树锁不构成例外，必须拒绝。
    Baseline other = seedThreadBaseline(store);
    WorkTarget otherWork = new WorkTarget(WorkTargetType.THREAD, other.threadId());

    // 只持有 baseline 树的树锁：对其它树的 Thread 回退写 COMMAND 必须拒绝
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lockTree(baseline.threadId());
                  tx.threads().lock(other.threadId());
                  tx.work().request(otherWork);
                  tx.commands().insert(List.of(command(other.threadId(), 1, TestIds.key(11))));
                }));
    assertTrue(store.transaction(tx -> tx.commands().find(other.threadId(), 1)).isEmpty());

    // 同时持有两棵树的树锁（升序）：同一回退写 COMMAND 合法
    inTransaction(
        store,
        tx -> {
          for (Long root :
              List.of(baseline.threadId(), other.threadId()).stream().sorted().toList()) {
            tx.threads().lockTree(root);
          }
          tx.threads().lock(other.threadId());
          tx.work().request(otherWork);
          tx.commands().insert(List.of(command(other.threadId(), 1, TestIds.key(11))));
        });
    assertTrue(store.transaction(tx -> tx.commands().find(other.threadId(), 1)).isPresent());
  }

  @Test
  void commandRankRejectionHappensBeforeAnyInsertEvenWhenCaught() {
    // 测试意图：锁序拒绝必须发生在 SQL/内存写入之前，调用方捕获校验异常也不能提交半条命令。
    Baseline other = seedThreadBaseline(store);
    inTransaction(
        store,
        tx -> {
          tx.threads().lockTree(baseline.threadId());
          tx.threads().lock(other.threadId());
          tx.work().request(new WorkTarget(WorkTargetType.THREAD, other.threadId()));
          assertThrows(
              IllegalStateException.class,
              () -> tx.commands().insert(List.of(command(other.threadId(), 1, TestIds.key(11)))));
          assertTrue(tx.commands().find(other.threadId(), 1).isEmpty());
        });
    assertTrue(store.transaction(tx -> tx.commands().find(other.threadId(), 1)).isEmpty());
  }

  @Test
  void commandMailboxOperationsRequireTheThreadLockFirst() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    // 未持有 thread lock 的 load 会被拒绝，锁序 Thread -> commands
    assertThrows(
        IllegalStateException.class,
        () -> store.transaction(tx -> tx.commands().loadQueued(baseline.threadId())));
    // 未持有 thread lock 的 insert 会被拒绝
    assertThrows(
        IllegalStateException.class,
        () ->
            inTransaction(
                store,
                tx ->
                    tx.commands()
                        .insert(List.of(command(baseline.threadId(), 9, TestIds.key(9))))));
    // 已锁定路径可正常工作
    assertTrue(
        store.<Boolean>transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return tx.commands().loadQueued(baseline.threadId()).size() == 1;
            }));
  }

  @Test
  void updateCommandsLifecycleIsRestrictedToQueuedTerminalTransitions() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    // QUEUED -> QUEUED 不是生命周期转换
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
                  tx.commands().update(List.of(queued));
                }));
    // 同事务内的 QUEUED -> APPLIED 之后的 terminal 转换会被拦下
    Long otherTurnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
          ThreadCommand applied = withConsumedTurnStart(queued, turnStartEntryId);
          ThreadCommand cancelled = withCancelledAt(queued, TestIds.key(1), T2);
          for (var batch : List.of(List.of(applied, cancelled), List.of(cancelled, applied))) {
            assertThrows(IllegalArgumentException.class, () -> tx.commands().update(batch));
            assertEquals(List.of(queued), tx.commands().loadQueued(baseline.threadId()));
          }
          tx.commands().update(List.of(applied));
          // APPLIED -> QUEUED（回退）
          assertThrows(IllegalArgumentException.class, () -> tx.commands().update(List.of(queued)));
          // APPLIED -> CANCELLED（跨到 CANCELLED）
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.commands().update(List.of(withCancelledAt(queued, TestIds.key(1), T2))));
          // APPLIED 改为带不同 consumed marker 的同 session TURN_START
          assertThrows(
              IllegalArgumentException.class,
              () ->
                  tx.commands()
                      .update(List.of(withConsumedTurnStart(queued, otherTurnStartEntryId))));
          // APPLIED 的精确 idempotent replay 可接受
          tx.commands().update(List.of(applied));
        });
    // CANCELLED 的精确 idempotent replay 可接受
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 2, TestIds.key(2))));
          ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
          ThreadCommand cancelled = withCancelledAt(queued, TestIds.key(1), T2);
          tx.commands().update(List.of(cancelled));
          tx.commands().update(List.of(cancelled));
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.commands().update(List.of(withCancelledAt(queued, TestIds.key(3), T2))));
          assertEquals(
              List.of(cancelled),
              tx.commands().loadCancelledByRequest(baseline.threadId(), TestIds.key(1)));
          assertTrue(
              tx.commands().loadCancelledByRequest(baseline.threadId(), TestIds.key(3)).isEmpty());
        });
    assertEquals(
        ThreadCommandState.CANCELLED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(baseline.threadId(), TestIds.key(2))
                        .orElseThrow())
            .state());
  }

  @Test
  void conflictingBatchLeavesAllCommandsQueuedAndAllowsExactReplay() {
    Long threadId = baseline.threadId();
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.commands()
              .insert(
                  List.of(
                      command(threadId, 1, TestIds.key(1)), command(threadId, 2, TestIds.key(2))));
          var queued = tx.commands().loadQueued(threadId);
          var original = TestIds.key(3);
          var other = TestIds.key(4);
          var first = withCancelledAt(queued.getFirst(), original, T2);
          var second = withCancelledAt(queued.getLast(), original, T2);
          var conflict = withCancelledAt(queued.getLast(), other, T2);
          assertThrows(
              IllegalArgumentException.class,
              () -> tx.commands().update(List.of(second, first, conflict)));
          assertEquals(queued, tx.commands().loadQueued(threadId));
          assertTrue(tx.commands().loadCancelledByRequest(threadId, original).isEmpty());
          assertTrue(tx.commands().loadCancelledByRequest(threadId, other).isEmpty());
          tx.commands()
              .update(List.of(second, first, withCancelledAt(queued.getLast(), original, T2)));
          assertEquals(
              List.of(first, second), tx.commands().loadCancelledByRequest(threadId, original));
        });
  }

  @Test
  void appliedCommandClearsPayloadWhileCancelledCommandKeepsPayload() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(baseline.threadId(), 2, TestIds.key(2))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          List<ThreadCommand> queued = tx.commands().loadQueued(baseline.threadId());
          tx.commands()
              .update(
                  List.of(
                      queued.get(0).markApplied(turnStartEntryId),
                      withCancelledAt(queued.get(1), TestIds.key(9), T2)));
        });
    store.transaction(
        tx -> {
          ThreadCommand applied =
              tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(1)).orElseThrow();
          assertEquals(ThreadCommandState.APPLIED, applied.state());
          assertEquals(ThreadCommandType.USER_MESSAGE, applied.type());
          assertNull(applied.payload());
          ThreadCommand cancelled =
              tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(2)).orElseThrow();
          assertEquals(ThreadCommandState.CANCELLED, cancelled.state());
          assertEquals(
              command(baseline.threadId(), 2, TestIds.key(2)).payload(), cancelled.payload());
          return null;
        });
  }

  @Test
  void insertCommandsAcceptsOnlyQueuedCommands() {
    ThreadCommand applied =
        withConsumedTurnStart(command(baseline.threadId(), 1, TestIds.key(1)), TestIds.id(77));
    ThreadCommand cancelled =
        withCancelledAt(command(baseline.threadId(), 2, TestIds.key(2)), TestIds.key(1), T2);
    assertThrows(
        IllegalArgumentException.class,
        () -> inTransaction(store, tx -> tx.commands().insert(List.of(applied))));
    assertThrows(
        IllegalArgumentException.class,
        () -> inTransaction(store, tx -> tx.commands().insert(List.of(cancelled))));
  }

  @Test
  void caughtLateInsertValidationFailureDoesNotCommitAnEarlierBatchItem() {
    ThreadCommand valid = command(baseline.threadId(), 1, TestIds.key(1));
    ThreadCommand invalid =
        withCancelledAt(command(baseline.threadId(), 2, TestIds.key(2)), TestIds.key(1), T2);
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          try {
            tx.commands().insert(List.of(valid, invalid));
          } catch (IllegalArgumentException ignored) {
            // 批量方法必须先完成所有 item 的校验，再进行第一次 mutation
          }
          return null;
        });
    assertTrue(
        store
            .transaction(
                tx -> tx.commands().findByIdempotencyKey(baseline.threadId(), TestIds.key(1)))
            .isEmpty());
  }

  @Test
  void caughtLateUpdateValidationFailureDoesNotCommitAnEarlierBatchItem() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(baseline.threadId(), 2, TestIds.key(2))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });

    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          List<ThreadCommand> queued = tx.commands().loadQueued(baseline.threadId());
          try {
            tx.commands()
                .update(
                    List.of(withConsumedTurnStart(queued.get(0), turnStartEntryId), queued.get(1)));
          } catch (IllegalArgumentException ignored) {
            // 第二个 item 仍为 QUEUED -> QUEUED 时，第一个 item 不应被 applied
          }
          return null;
        });

    List<ThreadCommandState> states =
        store.transaction(
            tx -> {
              tx.threads().lock(baseline.threadId());
              return tx.commands().loadQueued(baseline.threadId()).stream()
                  .map(ThreadCommand::state)
                  .toList();
            });
    assertEquals(List.of(ThreadCommandState.QUEUED, ThreadCommandState.QUEUED), states);
  }

  @Test
  void updateCommandsConsumedTurnStartMustReferenceSameSessionTurnStart() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 1, TestIds.key(1))));
        });
    // 位于 TURN_START 之下的 USER MESSAGE 不是 TURN_START Entry
    Long userEntryId =
        store.transaction(
            tx -> {
              Long turnStartId = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          turnStartId, baseline.sessionId(), baseline.rootEntryId(), T1));
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      new Entry(id, baseline.sessionId(), turnStartId, userMessagePayload(), T1));
              return id;
            });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
                  tx.commands().update(List.of(withConsumedTurnStart(queued, userEntryId)));
                }));
    // 其他 session 中的 TURN_START 不匹配 thread 当前 head session
    Baseline other = seedThreadBaseline(store);
    Long otherTurnStart =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries().insert(turnStartEntry(id, other.sessionId(), other.rootEntryId(), T1));
              return id;
            });
    assertThrows(
        IllegalArgumentException.class,
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
                  tx.commands().update(List.of(withConsumedTurnStart(queued, otherTurnStart)));
                }));
    // thread 当前 head session 中的 TURN_START 可接受
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          ThreadCommand queued = tx.commands().loadQueued(baseline.threadId()).get(0);
          tx.commands().update(List.of(withConsumedTurnStart(queued, turnStartEntryId)));
        });
    assertEquals(
        ThreadCommandState.APPLIED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(baseline.threadId(), TestIds.key(1))
                        .orElseThrow())
            .state());
  }

  /**
   * loadCancelledCommandsByRequest：只返回 (threadId, stopRequestId) 精确匹配的 CANCELLED 行，且按 sequence 升序。
   */
  @Test
  void loadCancelledCommandsByRequestIsScopedByThreadRequestAndOrdered() {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      command(baseline.threadId(), 1, TestIds.key(1)),
                      command(baseline.threadId(), 2, TestIds.key(2)),
                      command(baseline.threadId(), 3, TestIds.key(3)),
                      command(baseline.threadId(), 4, TestIds.key(4))));
        });
    Long otherThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.threadState(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          "sibling",
                          false,
                          1,
                          0,
                          T1,
                          T1));
              return id;
            });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              tx.threads().lock(otherThreadId);
              ThreadCommand foreign = command(otherThreadId, 1, TestIds.key(9));
              tx.commands().insert(List.of(foreign));
              tx.commands().update(List.of(withCancelledAt(foreign, TestIds.key(1), T2)));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          List<ThreadCommand> queued = tx.commands().loadQueued(baseline.threadId());
          // seq1 -> APPLIED；seq2 与 seq3 -> 同一 stop；seq4 -> 另一 stop。
          tx.commands()
              .update(
                  List.of(
                      withConsumedTurnStart(queued.get(0), turnStartEntryId),
                      withCancelledAt(queued.get(1), TestIds.key(1), T2),
                      withCancelledAt(queued.get(2), TestIds.key(1), T2),
                      withCancelledAt(queued.get(3), TestIds.key(2), T2)));
        });
    assertEquals(
        List.of(
            command(baseline.threadId(), 2, TestIds.key(2)).cancel(TestIds.key(1), T2),
            command(baseline.threadId(), 3, TestIds.key(3)).cancel(TestIds.key(1), T2)),
        store.transaction(
            tx -> tx.commands().loadCancelledByRequest(baseline.threadId(), TestIds.key(1))));
    // 另一 stop 的取消行不混入；另一 Thread 的相同 raw id 不混入。
    assertEquals(
        List.of(command(baseline.threadId(), 4, TestIds.key(4)).cancel(TestIds.key(2), T2)),
        store.transaction(
            tx -> tx.commands().loadCancelledByRequest(baseline.threadId(), TestIds.key(2))));
    assertEquals(
        List.of(command(otherThreadId, 1, TestIds.key(9)).cancel(TestIds.key(1), T2)),
        store.transaction(
            tx -> tx.commands().loadCancelledByRequest(otherThreadId, TestIds.key(1))));
  }

  /** Session 列表只公开 USER Thread。 */
  @Test
  void userThreadQueryFiltersByKind() {
    store.transaction(
        tx -> {
          Long childThreadId = tx.nextId();
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      baseline.sessionId(),
                      baseline.threadId(),
                      baseline.rootEntryId(),
                      null,
                      "subagent",
                      baseline.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1,
                      0,
                      T0,
                      T0));
          return null;
        });

    assertEquals(
        List.of(baseline.threadId()),
        store.transaction(tx -> tx.threads().listUserBySession(baseline.sessionId())).stream()
            .map(ThreadState::id)
            .toList());
  }

  /** listThreadsBySession：按 (created_at, id) 确定性序返回同 Session 的 Thread，跨 Session 不混入。 */
  @Test
  void listThreadsBySessionOrdersByCreatedAtThenId() {
    Long laterThreadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.threadState(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          "sibling",
                          false,
                          1,
                          0,
                          T1,
                          T1));
              return id;
            });
    Long sameTimeHigherId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads()
                  .insert(
                      StoreTestSupport.threadState(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          "sibling-b",
                          false,
                          1,
                          0,
                          T0,
                          T0));
              return id;
            });
    Baseline other = seedThreadBaseline(store);
    // createdAt 相同时按 id 升序，随后 createdAt 更大的排后；其他 Session 不列出。
    assertEquals(
        List.of(baseline.threadId(), sameTimeHigherId, laterThreadId),
        store.transaction(tx -> tx.threads().listBySession(baseline.sessionId())).stream()
            .map(thread -> thread.id())
            .toList());
    assertTrue(
        store.transaction(tx -> tx.threads().listBySession(other.sessionId())).stream()
            .noneMatch(thread -> thread.sessionId().equals(baseline.sessionId())));
  }

  @Test
  void idempotencyKeyIsScopedByKindWithinThread() {
    Long threadId = baseline.threadId();
    UUID key = TestIds.key(201);
    ThreadCommand external = command(threadId, 1, key);
    ThreadCommand internal =
        notificationCommand(threadId, 2, key, key, NotificationKind.JOB_RESULT, threadId);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId);
          tx.commands().insert(List.of(internal));
          assertTrue(tx.commands().findByIdempotencyKey(threadId, key).isEmpty());
          tx.commands().insert(List.of(external));
          assertEquals(external, tx.commands().findByIdempotencyKey(threadId, key).orElseThrow());
          assertEquals(
              internal,
              tx.commands()
                  .findByIdempotencyKey(threadId, CommandKeyKind.JOB_RESULT, key)
                  .orElseThrow());
        });
  }

  @Test
  void notificationCommandMustMatchItsOwnNotificationEntry() {
    // 测试意图：NOTIFICATION 命令必须精确匹配同四字段的 NOTIFICATION Entry；其它命令不得引用 NOTIFICATION Entry。
    UUID notificationId = TestIds.key(41);
    Long sourceThreadId = TestIds.id(42);
    insertNotificationCommand(notificationId, NotificationKind.JOB_RESULT, sourceThreadId, 1);
    Long matchingEntryId =
        insertNotificationEntry(notificationId, NotificationKind.JOB_RESULT, sourceThreadId);
    // 正向：四字段一致的 NOTIFICATION Entry 可被应用。
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          ThreadCommand queued =
              queuedCommand(tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(1));
          tx.commands().update(List.of(queued.markApplied(matchingEntryId)));
        });
    assertEquals(
        ThreadCommandState.APPLIED,
        store
            .transaction(
                tx ->
                    tx.commands()
                        .findByIdempotencyKey(
                            baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(1))
                        .orElseThrow())
            .state());

    // 负向：kind 不一致的 NOTIFICATION Entry 被拒绝。
    insertNotificationCommand(notificationId, NotificationKind.JOB_RESULT, sourceThreadId, 2);
    Long mismatchedEntryId =
        insertNotificationEntry(notificationId, NotificationKind.JOB_WAIT_REMINDER, sourceThreadId);
    assertCommandRejected(
        "NOTIFICATION applied entry must match the command payload",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued =
                      queuedCommand(
                          tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(2));
                  tx.commands().update(List.of(queued.markApplied(mismatchedEntryId)));
                }));

    // 负向：NOTIFICATION 命令不得引用非 NOTIFICATION Entry（TURN_START）。
    insertNotificationCommand(notificationId, NotificationKind.JOB_RESULT, sourceThreadId, 3);
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    assertCommandRejected(
        "NOTIFICATION command must apply its own NOTIFICATION entry",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued =
                      queuedCommand(
                          tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(3));
                  tx.commands().update(List.of(queued.markApplied(turnStartEntryId)));
                }));

    // 负向：其它命令不得引用 NOTIFICATION Entry。
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 4, TestIds.key(4))));
        });
    assertCommandRejected(
        "TURN_START",
        () ->
            inTransaction(
                store,
                tx -> {
                  tx.threads().lock(baseline.threadId());
                  ThreadCommand queued =
                      queuedCommand(
                          tx, baseline.threadId(), CommandKeyKind.EXTERNAL, TestIds.key(4));
                  tx.commands().update(List.of(queued.markApplied(matchingEntryId)));
                }));
  }

  @Test
  void hasAppliedNotificationAfterCountsOnlyAppliedNotificationsBeyondTheSequence() {
    // 测试意图：未接纳通知判据只看给定 sequence 之后已应用的 NOTIFICATION；QUEUED/CANCELLED 通知、已应用的其它命令与其它 Thread 都不算。
    Long sourceThreadId = TestIds.id(42);
    insertNotificationCommand(TestIds.key(41), NotificationKind.JOB_RESULT, sourceThreadId, 1);
    Long appliedEntryId =
        insertNotificationEntry(TestIds.key(41), NotificationKind.JOB_RESULT, sourceThreadId);
    insertNotificationCommand(TestIds.key(43), NotificationKind.JOB_RESULT, sourceThreadId, 2);
    insertNotificationCommand(TestIds.key(44), NotificationKind.JOB_RESULT, sourceThreadId, 3);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands().insert(List.of(command(baseline.threadId(), 4, TestIds.key(4))));
        });
    Long turnStartEntryId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.entries()
                  .insert(
                      turnStartEntry(
                          id,
                          baseline.sessionId(),
                          baseline.rootEntryId(),
                          baseline.threadId(),
                          T1));
              return id;
            });
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .update(
                  List.of(
                      queuedCommand(
                              tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(1))
                          .markApplied(appliedEntryId),
                      withCancelledAt(
                          queuedCommand(
                              tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(3)),
                          TestIds.key(9),
                          T2),
                      withConsumedTurnStart(
                          queuedCommand(
                              tx, baseline.threadId(), CommandKeyKind.EXTERNAL, TestIds.key(4)),
                          turnStartEntryId)));
        });

    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.commands().hasAppliedNotificationAfter(baseline.threadId(), 0)));
    assertFalse(
        store.<Boolean>transaction(
            tx -> tx.commands().hasAppliedNotificationAfter(baseline.threadId(), 1)));
    assertFalse(
        store.<Boolean>transaction(
            tx -> tx.commands().hasAppliedNotificationAfter(TestIds.id(99), 0)));
  }

  @Test
  void threadsWithUnconsumedNotificationUsesProvidedWatermarksPerThread() {
    Long sourceThreadId = TestIds.id(42);
    insertNotificationCommand(TestIds.key(41), NotificationKind.JOB_RESULT, sourceThreadId, 1);
    Long appliedEntryId =
        insertNotificationEntry(TestIds.key(41), NotificationKind.JOB_RESULT, sourceThreadId);
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .update(
                  List.of(
                      queuedCommand(
                              tx, baseline.threadId(), CommandKeyKind.JOB_RESULT, TestIds.key(1))
                          .markApplied(appliedEntryId)));
        });

    Map<Long, Long> watermarks = Map.of(baseline.threadId(), 0L, TestIds.id(99), 0L);
    assertEquals(
        Set.of(baseline.threadId()),
        store.readSnapshot(tx -> tx.commands().threadsWithUnconsumedNotification(watermarks)));

    Map<Long, Long> aboveSequence = Map.of(baseline.threadId(), 1L);
    assertTrue(
        store
            .readSnapshot(tx -> tx.commands().threadsWithUnconsumedNotification(aboveSequence))
            .isEmpty());
    for (long watermark : new long[] {0L, 1L, 2L}) {
      assertEquals(
          store.readSnapshot(
              tx -> tx.commands().hasAppliedNotificationAfter(baseline.threadId(), watermark)),
          store
              .readSnapshot(
                  tx ->
                      tx.commands()
                          .threadsWithUnconsumedNotification(
                              Map.of(baseline.threadId(), watermark)))
              .contains(baseline.threadId()));
    }
  }

  @Test
  void appliedCancellationDoesNotDemandInputOrConsumeEarlierQueuedInput() {
    UUID notificationId = TestIds.key(801);
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                notificationId,
                NotificationKind.JOB_RESULT,
                baseline.threadId(),
                new JobReceipt(
                    "cancelled-job",
                    JobKind.SUBAGENT,
                    JobStatus.CANCELLED,
                    "Review task",
                    "call-1",
                    baseline.threadId(),
                    null,
                    "cancelled",
                    null,
                    JobSource.NATIVE),
                null));
    inTransaction(
        store,
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          ThreadCommand cancellation =
              new ThreadCommand(
                  thread.id(),
                  2,
                  payload,
                  TestIds.key(802),
                  ThreadCommandPayloadJsonCodec.requestHash(payload),
                  null,
                  null,
                  null,
                  T0,
                  null,
                  CommandKeyKind.JOB_RESULT);
          tx.commands().insert(List.of(command(thread.id(), 1, TestIds.key(803)), cancellation));
          Long entryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      entryId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      payload.notification(),
                      T1));
          tx.commands().update(List.of(cancellation.markApplied(entryId)));
          tx.threads()
              .update(
                  thread.reserveCommandSequencesAdvanceHeadAndInput(
                      2, entryId, thread.inputThroughSequence(), T1));
        });
    assertFalse(
        store.<Boolean>transaction(
            tx -> tx.commands().hasAppliedNotificationAfter(baseline.threadId(), 0)));
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.commands().listQueued(baseline.threadId()).size()));
    assertEquals(
        0L,
        store.<Long>transaction(
            tx -> tx.threads().find(baseline.threadId()).orElseThrow().inputThroughSequence()));
  }

  @Test
  void appliedFailedNotificationStillDemandsInput() {
    UUID notificationId = TestIds.key(901);
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                notificationId,
                NotificationKind.JOB_RESULT,
                baseline.threadId(),
                new JobReceipt(
                    "failed-job",
                    JobKind.SUBAGENT,
                    JobStatus.FAILED,
                    "Review task",
                    "call-1",
                    baseline.threadId(),
                    null,
                    "failed",
                    null,
                    JobSource.NATIVE),
                null));
    inTransaction(
        store,
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          ThreadCommand command =
              new ThreadCommand(
                  thread.id(),
                  1,
                  payload,
                  TestIds.key(902),
                  ThreadCommandPayloadJsonCodec.requestHash(payload),
                  null,
                  null,
                  null,
                  T0,
                  null,
                  CommandKeyKind.JOB_RESULT);
          tx.commands().insert(List.of(command));
          Long entryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      entryId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      payload.notification(),
                      T1));
          tx.commands().update(List.of(command.markApplied(entryId)));
        });
    assertTrue(
        store.<Boolean>transaction(
            tx -> tx.commands().hasAppliedNotificationAfter(baseline.threadId(), 0)));
  }

  /** 断言命令更新被拒绝且异常信息包含给定片段。 */
  private static void assertCommandRejected(String fragment, Runnable action) {
    IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, action::run);
    assertTrue(ex.getMessage().contains(fragment), () -> "unexpected message: " + ex.getMessage());
  }

  /** 按 idempotencyKey 取队列命令，避免其它仍处于 QUEUED 的命令影响选择。 */
  private static ThreadCommand queuedCommand(
      HarnessStore.Transaction tx, Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {
    return tx.commands().loadQueued(threadId).stream()
        .filter(
            command ->
                command.keyKind() == keyKind && command.idempotencyKey().equals(idempotencyKey))
        .findFirst()
        .orElseThrow();
  }

  /** 写入 NOTIFICATION 命令；sequence 与 idempotencyKey 相同以便定位。 */
  private void insertNotificationCommand(
      UUID notificationId, NotificationKind kind, Long sourceThreadId, long sequence) {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      notificationCommand(
                          baseline.threadId(),
                          sequence,
                          TestIds.key(sequence),
                          notificationId,
                          kind,
                          sourceThreadId)));
        });
  }

  /** 在根 Entry 下写入 NOTIFICATION Entry 并返回其 id。 */
  private Long insertNotificationEntry(
      UUID notificationId, NotificationKind kind, Long sourceThreadId) {
    return store.transaction(
        tx -> {
          Long id = tx.nextId();
          tx.entries()
              .insert(
                  notificationEntry(
                      id,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      notificationId,
                      kind,
                      sourceThreadId,
                      T1));
          return id;
        });
  }

  @Test
  void appliedAndQueuedNotificationWakeQueriesMatchJavaWakesModelForBothRecipientKinds() {
    ThreadState subagent = seedSubagentThread();
    for (Long recipientId : List.of(baseline.threadId(), subagent.id())) {
      ThreadKind recipientKind =
          store.transaction(tx -> tx.threads().find(recipientId).orElseThrow().kind());
      List<NotificationPayload> samples =
          List.of(
              jobSample(JobStatus.COMPLETED, null),
              jobSample(JobStatus.FAILED, null),
              jobSample(JobStatus.TIMED_OUT, null),
              jobSample(JobStatus.UNKNOWN, null),
              jobSample(JobStatus.CANCELLED, null),
              jobSample(JobStatus.CANCELLED, JobCancelReason.USER),
              jobSample(JobStatus.CANCELLED, JobCancelReason.MODEL),
              jobSample(JobStatus.CANCELLED, JobCancelReason.ACCESS_REVOKED),
              jobSample(JobStatus.CANCELLED, JobCancelReason.OWNER_STOPPED),
              jobSample(JobStatus.UNKNOWN, JobCancelReason.USER),
              jobSample(JobStatus.UNKNOWN, JobCancelReason.MODEL),
              new NotificationPayload(
                  UUID.randomUUID(),
                  NotificationKind.JOB_WAIT_REMINDER,
                  baseline.threadId(),
                  null,
                  new JobWaitReminder(
                      2, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 5, "Shell job")))));

      store.transaction(
          tx -> {
            ThreadState thread = tx.threads().lock(recipientId).orElseThrow();
            List<ThreadCommand> commands = new ArrayList<>();
            for (int i = 0; i < samples.size(); i++) {
              long sequence = i + 1L;
              NotificationCommandPayload cmdPayload =
                  new NotificationCommandPayload(samples.get(i));
              commands.add(
                  new ThreadCommand(
                      recipientId,
                      sequence,
                      cmdPayload,
                      TestIds.key(sequence),
                      ThreadCommandPayloadJsonCodec.requestHash(cmdPayload),
                      null,
                      null,
                      null,
                      T0,
                      null,
                      samples.get(i).kind() == NotificationKind.JOB_RESULT
                          ? CommandKeyKind.JOB_RESULT
                          : CommandKeyKind.EXTERNAL));
            }
            tx.commands().insert(commands);

            Long parent = thread.headEntryId();
            for (int i = 0; i < samples.size(); i++) {
              // Test each sample in isolation: a later budget reminder must not mask a bad wake.
              long after = i;
              boolean expected = recipientKind.wakesModelFor(samples.get(i));
              String context = recipientKind + " at sample " + i;
              assertEquals(
                  expected,
                  ThreadInputDemand.hasQueuedDemand(List.of(commands.get(i)), recipientKind),
                  context);
              assertFalse(tx.commands().hasAppliedNotificationAfter(recipientId, after), context);
              Long entryId = tx.nextId();
              tx.entries()
                  .insert(new Entry(entryId, thread.sessionId(), parent, samples.get(i), T1));
              parent = entryId;
              tx.commands().update(List.of(commands.get(i).markApplied(entryId)));
              assertEquals(
                  expected, tx.commands().hasAppliedNotificationAfter(recipientId, after), context);
              assertEquals(
                  expected,
                  tx.commands()
                      .threadsWithUnconsumedNotification(Map.of(recipientId, after))
                      .contains(recipientId),
                  context);
            }
            return null;
          });

      for (long watermark = 0; watermark <= samples.size() + 1; watermark++) {
        final long after = watermark;
        boolean expected = false;
        for (int i = (int) watermark; i < samples.size(); i++) {
          if (recipientKind.wakesModelFor(samples.get(i))) {
            expected = true;
            break;
          }
        }
        boolean actual =
            store.transaction(tx -> tx.commands().hasAppliedNotificationAfter(recipientId, after));
        assertEquals(expected, actual, "recipient=" + recipientKind + " after=" + watermark);
      }
      List<ThreadCommand> queued = store.transaction(tx -> tx.commands().listQueued(recipientId));
      assertTrue(queued.isEmpty(), "all inserted notification commands were applied");
    }
  }

  private ThreadState seedSubagentThread() {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootId = tx.nextId();
          Long threadId = tx.nextId();
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootId, sessionId));
          ThreadState template = StoreTestSupport.thread(threadId, sessionId, rootId);
          ThreadState subagent =
              new ThreadState(
                  template.id(),
                  template.sessionId(),
                  baseline.threadId(),
                  template.headEntryId(),
                  null,
                  "subagent-recipient",
                  baseline.threadId(),
                  null,
                  ThreadKind.SUBAGENT,
                  null,
                  ThreadExecutionControl.RUNNABLE,
                  0L,
                  template.nextCommandSequence(),
                  0L,
                  template.createdAt(),
                  template.updatedAt());
          tx.threads().insert(subagent);
          return subagent;
        });
  }

  private NotificationPayload jobSample(JobStatus status, JobCancelReason reason) {
    return new NotificationPayload(
        UUID.randomUUID(),
        NotificationKind.JOB_RESULT,
        baseline.threadId(),
        new JobReceipt(
            "job-" + UUID.randomUUID(),
            JobKind.SUBAGENT,
            status,
            "job",
            null,
            null,
            null,
            null,
            reason,
            JobSource.NATIVE),
        null);
  }
}
