package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.askUserRequest;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.askUserResponse;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.ASK_USER_QUESTIONNAIRE;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.askUserBinding;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.command;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.hostBinding;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.inTransaction;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolCall;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationError;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.builtin.port.store.StreamCheckpoint;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.platform.environment.EnvironmentTestFixtures;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;
import fun.fengwk.kkstudio.platform.harness.notification.HarnessNotificationChannel;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * 事务内 Harness 失效通知的 PostgreSQL 集成验证：走真实生产写入口，断言提交后才投递。
 *
 * <p>通知经 {@code NotificationBus} 加入真实写事务；每条断言都只能由生产写路径自己发布的通知满足。
 */
class PostgresqlHarnessTransactionNotificationTest {

  private static final String SNAPSHOT_CHANNEL = HarnessNotificationChannel.THREAD_SNAPSHOT;
  private static final String TREE_CHANNEL = HarnessNotificationChannel.THREAD_TREE;
  private static final String INTERACTION_CHANNEL = HarnessNotificationChannel.TOOL_INTERACTION;
  private static final EnvironmentId ENVIRONMENT = EnvironmentId.of(TestIds.id(901));

  private HarnessStore store;
  private DataSource dataSource;
  private HarnessRuntime runtime;

  enum FailurePoint {
    AUTO_COMMIT,
    LISTEN,
    UNWRAP
  }

  @ParameterizedTest
  @EnumSource(FailurePoint.class)
  void listenerInitializationClosesConnectionAndKeepsCause(FailurePoint point) throws SQLException {
    DataSource source = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    Statement statement = mock(Statement.class);
    when(source.getConnection()).thenReturn(connection);
    when(connection.createStatement()).thenReturn(statement);
    SQLException failure = new SQLException(point.name());
    SQLException close = new SQLException("close");
    doThrow(close).when(connection).close();
    switch (point) {
      case AUTO_COMMIT -> doThrow(failure).when(connection).setAutoCommit(true);
      case LISTEN -> when(statement.execute("LISTEN " + SNAPSHOT_CHANNEL)).thenThrow(failure);
      case UNWRAP -> when(connection.unwrap(PGConnection.class)).thenThrow(failure);
    }
    SQLException thrown =
        assertThrows(SQLException.class, () -> InvalidationListener.openThreadSnapshots(source));
    verify(connection).close();
    assertSame(failure, thrown);
    assertEquals(List.of(close), List.of(thrown.getSuppressed()));
  }

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    dataSource = PostgresqlHarnessStoreFixture.dataSource();
    runtime =
        new HarnessRuntime(
            store, builtinRegistry(store, (threadId, sessionId, path, prep) -> null), () -> null);
  }

  /**
   * 测试意图：Thread 插入与真实 version 变化在同一位置发布快照 + tree 失效信号，且 tree payload 是沿不可变祖先链解析的真实执行根；同 version 的
   * exact replay 静默，回滚不发任何通知。
   */
  @Test
  void threadInsertAndVersionChangePublishSnapshotAndTreeAtTrueRoot() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain rootChain = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain childChain =
        seedToolChain(store, root, rootChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    ToolChain grandChildChain =
        seedToolChain(store, root, childChain.threadId(), rootChain.threadId(), ToolKind.BASH);

    try (InvalidationListener listener = InvalidationListener.openSnapshotsAndTree(dataSource)) {
      // 回滚不投递：同一写入口插入新 Thread 后回滚，任何 channel 都不得收到通知。
      assertThrows(
          IllegalStateException.class,
          () ->
              store.transaction(
                  tx -> {
                    tx.threads()
                        .insert(
                            plainThread(
                                tx.nextId(),
                                root.sessionId(),
                                rootChain.threadId(),
                                root.rootEntryId()));
                    throw new IllegalStateException("rollback");
                  }));
      listener.assertSilent();

      // 插入子 Thread：version 为子自身，tree 为真实执行根。
      Long insertedChild =
          store.transaction(
              tx -> {
                Long id = tx.nextId();
                tx.threads()
                    .insert(
                        plainThread(
                            id, root.sessionId(), rootChain.threadId(), root.rootEntryId()));
                return id;
              });
      listener.expectExactly(
          snapshotNotification(insertedChild),
          snapshotNotification(rootChain.threadId()),
          treeNotification(rootChain.threadId()));

      // 同 version exact replay 不视为变化，保持静默。
      inTransaction(
          store,
          tx -> {
            tx.threads().lock(rootChain.threadId()).orElseThrow();
            ThreadState stored = tx.threads().find(rootChain.threadId()).orElseThrow();
            tx.threads().update(stored);
          });
      listener.assertSilent();

      // 孙 Thread 真实 version 变化：version 为孙自身，tree 仍为真实执行根。
      inTransaction(
          store,
          tx -> {
            tx.threads().lock(grandChildChain.threadId()).orElseThrow();
            ThreadState stored = tx.threads().find(grandChildChain.threadId()).orElseThrow();
            tx.threads().update(stored.reserveCommandSequences(1, T4));
          });
      listener.expectExactly(
          snapshotNotification(grandChildChain.threadId()),
          snapshotNotification(childChain.threadId()),
          treeNotification(rootChain.threadId()));
    }
  }

  /** 删除没有 sidecar 的 Thread 与它的 THREAD Work 时仍定点失效被删 Thread 快照。 */
  @Test
  void deletingThreadWithThreadWorkPublishesSnapshotSignal() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    Long threadId =
        store.transaction(
            tx -> {
              Long id = tx.nextId();
              tx.threads().lockTree(parent.threadId());
              tx.threads().lock(parent.threadId()).orElseThrow();
              tx.threads()
                  .insert(plainThread(id, root.sessionId(), parent.threadId(), root.rootEntryId()));
              tx.work().request(new WorkTarget(WorkTargetType.THREAD, id));
              return id;
            });

    try (InvalidationListener listener = InvalidationListener.openThreadSnapshots(dataSource)) {
      store.transaction(
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(threadId).orElseThrow();
            tx.threads().delete(List.of(threadId), new DriverRegistry());
            return null;
          });
      listener.expectExactly(snapshotNotification(threadId));
    }
  }

  @Test
  void childStepAndToolBoundariesInvalidateParentWithoutChangingItsVersion() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain child =
        seedToolChain(store, root, parent.threadId(), parent.threadId(), ToolKind.BASH);
    long version =
        store.transaction(tx -> tx.threads().find(parent.threadId()).orElseThrow().version());
    try (InvalidationListener listener = InvalidationListener.openThreadSnapshots(dataSource)) {
      inTransaction(
          store,
          tx -> {
            var thread = tx.threads().lock(child.threadId()).orElseThrow();
            tx.threads().update(thread.touchVersion(T2));
          });
      listener.expectExactly(
          snapshotNotification(child.threadId()), snapshotNotification(parent.threadId()));
      updateTool(store, child.toolId(), tool -> tool.markApprovalNotRequired(T2));
      listener.expectExactly(
          snapshotNotification(child.threadId()), snapshotNotification(parent.threadId()));
      updateTool(store, child.toolId(), tool -> tool.markRunning(T4));
      listener.expectExactly(
          snapshotNotification(child.threadId()), snapshotNotification(parent.threadId()));
    }
    assertEquals(
        version,
        store
            .<Long>transaction(tx -> tx.threads().find(parent.threadId()).orElseThrow().version())
            .longValue());
  }

  @Test
  void childRunningToolIsExposedAsJobActivity() {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain child =
        seedToolChain(store, root, parent.threadId(), parent.threadId(), ToolKind.BASH);
    inTransaction(
        store,
        tx -> {
          var thread = tx.threads().lock(child.threadId()).orElseThrow();
          var source = command(child.threadId(), 1L, TestIds.key(tx.nextId()));
          tx.commands().insert(List.of(source));
          tx.commands().loadQueued(child.threadId());
          tx.commands().update(List.of(source.markApplied(child.turnStartId())));
          tx.threads().update(thread.reserveCommandSequences(1, T2));
          tx.joins()
              .insert(
                  new ThreadJoin(
                      tx.nextId(),
                      parent.threadId(),
                      child.threadId(),
                      1L,
                      null,
                      null,
                      null,
                      T2,
                      T2,
                      JoinDelivery.NOTIFY_PARENT,
                      "Inspect",
                      "call-1"));
        });
    inTransaction(
        store,
        tx -> {
          ThreadState current = tx.threads().lock(child.threadId()).orElseThrow();
          Long assistantEntryId = tx.tools().find(child.toolId()).orElseThrow().assistantEntryId();
          tx.threads().update(current.advanceHead(assistantEntryId, T2));
        });
    updateTool(store, child.toolId(), tool -> tool.markApprovalNotRequired(T2));
    updateTool(store, child.toolId(), tool -> tool.markRunning(T4));
    var jobs = runtime.getThreadSnapshot(parent.threadId()).jobs();
    assertEquals(1, jobs.size());
    assertEquals(toolCall("call-1").toolName(), jobs.getFirst().activity());
    assertEquals(1, jobs.getFirst().toolCalls());
  }

  /** 同版本的 durable checkpoint 仍发布 Thread 快照失效，且 rollback 不发布。 */
  @Test
  void checkpointChangePublishesSnapshotSignalWithoutVersionChange() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain chain =
        seedToolChain(store, root, parent.threadId(), parent.threadId(), ToolKind.BASH, true);
    Long modelId = chain.modelId();
    long versionBefore =
        store.transaction(tx -> tx.threads().find(chain.threadId()).orElseThrow().version());
    StreamCheckpoint checkpoint = new StreamCheckpoint(1, 1L, "partial", null);
    var before = runtime.getCurrentThreadSnapshot(chain.threadId());
    assertEquals(0L, before.generation().sequence());
    var attempt = runtime.generationAttempt(chain.threadId()).orElseThrow();
    assertEquals(modelId, attempt.generationId());
    assertEquals(1, attempt.attempt());
    assertEquals(before.generation().status(), attempt.status());

    try (InvalidationListener listener = InvalidationListener.openThreadSnapshots(dataSource)) {
      assertThrows(
          IllegalStateException.class,
          () ->
              store.transaction(
                  tx -> {
                    ModelInvocation model =
                        builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
                    builtin(store, tx).updateModelInvocation(model.checkpoint(checkpoint, T3));
                    throw new IllegalStateException("rollback");
                  }));
      listener.assertSilent();

      store.transaction(
          tx -> {
            ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
            builtin(store, tx).updateModelInvocation(model.checkpoint(checkpoint, T3));
            return null;
          });
      listener.expectExactly(snapshotNotification(chain.threadId()));
      var after = runtime.getThreadSnapshot(chain.threadId(), before.thread().headEntryId());
      assertEquals(before.thread(), after.thread());
      assertTrue(after.entrySlice().entries().isEmpty());
      assertEquals(1L, after.generation().sequence());
      assertEquals(
          versionBefore,
          store
              .transaction(tx -> tx.threads().find(chain.threadId()).orElseThrow().version())
              .longValue());
    }
  }

  /** 测试意图：审批等待的进入、等待态内重写、离开等待与删除等待调用都按真实执行根失效交互列表。 */
  @Test
  void toolWaitingApprovalTransitionsAndWaitingDeletionPublishInteractionAtTrueRoot()
      throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain rootChain = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain childChain =
        seedToolChain(store, root, rootChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    ToolChain grandChildChain =
        seedToolChain(store, root, childChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    ToolChain deletionChain =
        seedToolChain(store, root, rootChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    Long interactionRoot = rootChain.threadId();

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      // READY -> WAITING_APPROVAL
      updateTool(
          store,
          grandChildChain.toolId(),
          tool -> tool.requestApproval("needs approval", null, T2));
      listener.expectExactly(
          interactionNotification(interactionRoot), treeNotification(interactionRoot));

      // 等待态内重写（精确 replay）仍属等待态，继续失效。
      updateTool(store, grandChildChain.toolId(), tool -> tool);
      listener.expectExactly(interactionNotification(interactionRoot));

      // WAITING_APPROVAL -> READY（审批通过）离开等待。
      updateTool(
          store,
          grandChildChain.toolId(),
          tool ->
              tool.decideApproval(
                  ToolApprovalDecision.ALLOWED, UUID.randomUUID(), nextFixtureId(), "ok", T3, T3));
      listener.expectExactly(
          interactionNotification(interactionRoot), treeNotification(interactionRoot));

      // 删除等待调用：删除前解析真实执行根，且绝不伪造 version。
      updateTool(
          store, deletionChain.toolId(), tool -> tool.requestApproval("needs approval", null, T3));
      listener.expectExactly(
          interactionNotification(interactionRoot), treeNotification(interactionRoot));
      inTransaction(
          store,
          tx -> {
            tx.tools().lock(deletionChain.toolId()).orElseThrow();
            assertEquals(1, tx.tools().deleteByIds(List.of(deletionChain.toolId())));
          });
      listener.expectExactly(interactionNotification(interactionRoot));
    }
  }

  /** 测试意图：人工输入等待（WAITING_INPUT）的进入、等待态内重写与离开都要失效交互列表。 */
  @Test
  void toolWaitingInputTransitionsPublishInteractionAtTrueRoot() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain askChain = seedToolChain(store, root, null, null, ToolKind.ASK_USER);

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      updateTool(store, askChain.toolId(), tool -> tool.requestInput(T2));
      listener.expectExactly(
          interactionNotification(askChain.threadId()), treeNotification(askChain.threadId()));

      updateTool(store, askChain.toolId(), tool -> tool);
      listener.expectExactly(interactionNotification(askChain.threadId()));

      updateTool(
          store,
          askChain.toolId(),
          tool -> tool.cancel(new ToolInvocationError("CANCELLED", "stopped"), T3));
      listener.expectExactly(
          interactionNotification(askChain.threadId()), treeNotification(askChain.threadId()));
    }
  }

  /** 测试意图：只有 Tool 状态迁移使执行树失效；非状态字段变化不发树提示。 */
  @Test
  void toolStatusUpdatesInvalidateTreeOnlyWhenStatusChanges() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain chain = seedToolChain(store, root, null, null, ToolKind.BASH, true);

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(chain.threadId());
            tx.threads().lock(chain.threadId()).orElseThrow();
            ModelInvocation model =
                builtin(store, tx).lockModelInvocation(chain.modelId()).orElseThrow();
            builtin(store, tx)
                .updateModelInvocation(
                    model.checkpoint(new StreamCheckpoint(model.attempt(), 1, "partial", ""), T2));
          });
      listener.assertSilent();
      updateTool(store, chain.toolId(), tool -> tool.markApprovalNotRequired(T2));
      listener.assertSilent();
      listener.assertSilent();
      updateTool(store, chain.toolId(), tool -> tool.markRunning(T4));
      listener.expectExactly(treeNotification(chain.threadId()));
    }
  }

  /** Tests that join incompleteness changes invalidate the parent tree but reminders do not. */
  @Test
  void joinObligationChangesPublishTreeOnlyWhenIncompleteStateChanges() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain child =
        seedToolChain(store, root, parent.threadId(), parent.threadId(), ToolKind.BASH);
    new JdbcTemplate(dataSource)
        .update(
            """
            insert into harness_thread_command(
              thread_id, sequence, kind, payload, idempotency_key, request_hash, created_at
            ) values (?, 1, 'USER_MESSAGE', '{}'::jsonb, ?, repeat('a', 64), current_timestamp)
            """,
            child.threadId(),
            UUID.randomUUID());
    ThreadJoin join =
        new ThreadJoin(
            nextFixtureId(),
            parent.threadId(),
            child.threadId(),
            1,
            null,
            null,
            null,
            T1,
            T1,
            JoinDelivery.SETTLE_OWNER_TURN,
            "Agent task",
            null);

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(child.threadId()).orElseThrow();
            tx.joins().insert(join);
          });
      listener.expectExactly(treeNotification(parent.threadId()));

      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(child.threadId()).orElseThrow();
            tx.joins().update(join);
          });
      listener.assertSilent();

      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(child.threadId()).orElseThrow();
            tx.joins().update(join.match(child.turnStartId(), null, T3));
          });
      listener.expectExactly(treeNotification(parent.threadId()));
    }
  }

  /** Ledger-only changes refresh both projections without manufacturing a Thread version. */
  @Test
  void unconfirmedExecutionExitChangesInvalidateSnapshotAndTreeWithoutVersionChange()
      throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain parent = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain chain =
        seedToolChain(store, root, parent.threadId(), parent.threadId(), ToolKind.BASH);
    ExecutionExitFact fact =
        ExecutionExitFixtures.fact(
            nextFixtureId(),
            chain.threadId(),
            chain.turnStartId(),
            chain.modelId(),
            1,
            UUID.randomUUID(),
            ExecutionExitKind.DRIVER,
            null,
            null,
            ExecutionExitState.UNCONFIRMED,
            T1,
            null,
            null);

    try (InvalidationListener listener =
        InvalidationListener.open(dataSource, List.of(SNAPSHOT_CHANNEL, TREE_CHANNEL))) {
      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.exits().register(fact);
          });
      listener.expectExactly(
          snapshotNotification(chain.threadId()), treeNotification(parent.threadId()));

      inTransaction(
          store,
          tx -> {
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.exits().markAccessRevoked(fact, T2);
          });
      listener.expectExactly(
          snapshotNotification(chain.threadId()), treeNotification(parent.threadId()));

      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.exits().confirm(fact, ExecutionExitState.STUDIO_EXITED, T3);
          });
      listener.expectExactly(
          snapshotNotification(chain.threadId()), treeNotification(parent.threadId()));

      inTransaction(
          store,
          tx -> {
            tx.threads().lockTree(parent.threadId());
            tx.threads().lock(parent.threadId()).orElseThrow();
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.exits().confirm(fact, ExecutionExitState.STUDIO_EXITED, T4);
          });
      listener.assertSilent();
    }
  }

  /** 测试意图：删除 Thread 时按删除前解析的真实执行根在原 tree channel 定点失效（子/孙变化归到真根）。 */
  @Test
  void threadDeletionPublishesTargetedTreeRoot() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain rootChain = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain childChain =
        seedToolChain(store, root, rootChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    ToolChain grandChildChain =
        seedToolChain(store, root, childChain.threadId(), rootChain.threadId(), ToolKind.BASH);

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      // 删除 child + grandchild，存活 root 是受影响真根；删除的 READY 调用不产生交互失效。
      int deletedChildren =
          store.transaction(
              tx -> {
                tx.threads().lockTree(rootChain.threadId());
                tx.threads().lock(childChain.threadId()).orElseThrow();
                tx.threads().lock(grandChildChain.threadId()).orElseThrow();
                return tx.threads()
                    .delete(
                        List.of(childChain.threadId(), grandChildChain.threadId()),
                        builtinRegistry(
                            store, (threadId, rootSessionId, path, preparationJson) -> null));
              });
      assertEquals(2, deletedChildren);
      listener.expectExactly(treeNotification(rootChain.threadId()));

      // 整棵树（含根）删除：删除前取得根身份，删除后仍定点失效该根。
      int deletedRoot =
          store.transaction(
              tx -> {
                tx.threads().lockTree(rootChain.threadId());
                tx.threads().lock(rootChain.threadId()).orElseThrow();
                return tx.threads()
                    .delete(
                        List.of(rootChain.threadId()),
                        builtinRegistry(
                            store, (threadId, rootSessionId, path, preparationJson) -> null));
              });
      assertEquals(1, deletedRoot);
      listener.expectExactly(treeNotification(rootChain.threadId()));
    }
  }

  /** 测试意图：未提交的写入对 LISTEN 连接不可见，提交后才投递（NOTIFY 只在提交时发送）。 */
  @Test
  void uncommittedThreadWriteIsInvisibleUntilCommit() throws Exception {
    SessionRoot root = seedSessionRoot(store);
    ToolChain rootChain = seedToolChain(store, root, null, null, ToolKind.BASH);

    ExecutorService executor = Executors.newSingleThreadExecutor();
    CountDownLatch written = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    try (InvalidationListener listener = InvalidationListener.openSnapshotsAndTree(dataSource)) {
      Future<Long> future =
          executor.submit(
              () ->
                  store.transaction(
                      tx -> {
                        Long id = tx.nextId();
                        tx.threads()
                            .insert(
                                plainThread(
                                    id,
                                    root.sessionId(),
                                    rootChain.threadId(),
                                    root.rootEntryId()));
                        written.countDown();
                        await(release);
                        return id;
                      }));
      assertTrue(written.await(10, TimeUnit.SECONDS));
      // 事务已写入但未提交：通知必须不可见。
      listener.assertSilent();
      release.countDown();
      Long childId = future.get(10, TimeUnit.SECONDS);
      listener.expectExactly(
          snapshotNotification(childId),
          snapshotNotification(rootChain.threadId()),
          treeNotification(rootChain.threadId()));
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * 测试意图：冻结了 route_key 的 TOOL Work 在 create/reset/claim/cleanup 边界必须失效待处理读模型，使「环境离线后
   * 才产生的新调用」在查询中可见；payload 复用 interaction channel 的真实执行根。
   */
  @Test
  void environmentBoundToolWorkBoundariesPublishInteractionAtTrueRoot() throws SQLException {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UUID node = UUID.randomUUID();
    seedEnvironmentConnection(jdbc, ENVIRONMENT, node);
    SessionRoot root = seedSessionRoot(store);
    ToolChain rootChain = seedToolChain(store, root, null, null, ToolKind.BASH);
    ToolChain chain =
        seedToolChain(store, root, rootChain.threadId(), rootChain.threadId(), ToolKind.BASH);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, chain.toolId());

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      requestEnvironmentWork(store, chain.threadId(), target, ENVIRONMENT);
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      // reset（重复唤醒）仍改变待领取事实。
      requestEnvironmentWork(store, chain.threadId(), target, ENVIRONMENT);
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      ClaimedWork claim =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.TOOL, UUID.randomUUID(), Duration.ofSeconds(60), node))
              .orElseThrow();
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      // cleanup/reset：重排清租约使 Work 可能重新进入待领取。
      inTransaction(store, tx -> tx.work().reschedule(claim, Duration.ZERO));
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      ClaimedWork reclaimed =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.TOOL, UUID.randomUUID(), Duration.ofSeconds(60), node))
              .orElseThrow();
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      // cleanup：终态删除。
      store.transaction(tx -> tx.work().complete(reclaimed));
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      requestEnvironmentWork(store, chain.threadId(), target, ENVIRONMENT);
      listener.expectExactly(interactionNotification(rootChain.threadId()));

      inTransaction(
          store,
          tx -> {
            tx.threads().lock(chain.threadId()).orElseThrow();
            assertTrue(tx.work().delete(target));
          });
      listener.expectExactly(interactionNotification(rootChain.threadId()));
    }
  }

  /** 测试意图：LOCAL_EXECUTION request、claim、yield/reschedule、reclaim 与 complete 全程不向工具交互频道广播。 */
  @Test
  void localTurnWorkLifecycleStaysSilentOnToolInteractionChannel() throws SQLException {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UUID node = UUID.randomUUID();
    seedEnvironmentConnection(jdbc, ENVIRONMENT, node);
    SessionRoot root = seedSessionRoot(store);
    ToolChain chain = seedToolChain(store, root, null, null, ToolKind.BASH);
    HarnessStore localStore =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            new DataSourceTransactionManager(dataSource),
            PostgresqlHarnessStoreFixture.idGenerator(),
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(PostgresqlLocalTurnStorage.factory()));
    Long runId = nextFixtureId();
    jdbc.update(
        """
        insert into local_execution
            (id, session_id, thread_id, launch_entry_id, environment_id, plan)
        values (?, ?, ?, ?, ?, '{}'::jsonb)
        """,
        runId,
        root.sessionId(),
        chain.threadId(),
        root.rootEntryId(),
        ENVIRONMENT.value());
    WorkTarget target = new WorkTarget(LocalTurnWorker.TYPE, runId);

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      inTransaction(
          localStore,
          tx -> {
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.work().request(target, ENVIRONMENT);
          });
      listener.assertSilent();

      ClaimedWork claim =
          localStore
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              LocalTurnWorker.TYPE,
                              UUID.randomUUID(),
                              Duration.ofSeconds(60),
                              node))
              .orElseThrow();
      listener.assertSilent();

      inTransaction(localStore, tx -> tx.work().reschedule(claim, Duration.ZERO));
      listener.assertSilent();

      ClaimedWork reclaimed =
          localStore
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              LocalTurnWorker.TYPE,
                              UUID.randomUUID(),
                              Duration.ofSeconds(60),
                              node))
              .orElseThrow();
      listener.assertSilent();

      localStore.transaction(tx -> tx.work().complete(reclaimed));
      listener.assertSilent();
    }
  }

  /** 测试意图：未冻结环境亲和性的 Work 变化不产生环境等待失效，避免把普通唤醒误标成人工等待。 */
  @Test
  void workWithoutEnvironmentAffinityStaysSilentOnInteractionChannel() throws SQLException {
    SessionRoot root = seedSessionRoot(store);
    ToolChain chain = seedToolChain(store, root, null, null, ToolKind.BASH);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, chain.toolId());

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      inTransaction(
          store,
          tx -> {
            tx.threads().lock(chain.threadId()).orElseThrow();
            tx.work().request(target);
          });
      listener.assertSilent();

      ClaimedWork claim =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.TOOL, UUID.randomUUID(), Duration.ofSeconds(60), null))
              .orElseThrow();
      listener.assertSilent();

      store.transaction(tx -> tx.work().complete(claim));
      listener.assertSilent();
    }
  }

  /** 测试意图：环境亲和 TOOL Work 的来源调用被清理后，后续 Work 终态不再广播全量 resync。 */
  @Test
  void environmentWorkStaysSilentWhenToolSourceIsAlreadyDeleted() throws SQLException {
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    UUID node = UUID.randomUUID();
    seedEnvironmentConnection(jdbc, ENVIRONMENT, node);
    SessionRoot root = seedSessionRoot(store);
    ToolChain chain = seedToolChain(store, root, null, null, ToolKind.BASH);
    WorkTarget target = new WorkTarget(WorkTargetType.TOOL, chain.toolId());

    try (InvalidationListener listener = InvalidationListener.openTreeAndInteractions(dataSource)) {
      requestEnvironmentWork(store, chain.threadId(), target, ENVIRONMENT);
      listener.expectExactly(interactionNotification(chain.threadId()));

      ClaimedWork claim =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.TOOL, UUID.randomUUID(), Duration.ofSeconds(60), node))
              .orElseThrow();
      listener.expectExactly(interactionNotification(chain.threadId()));

      // 清理来源调用：READY 调用删除本身不属等待态，保持静默。
      inTransaction(
          store,
          tx -> {
            tx.tools().lock(chain.toolId()).orElseThrow();
            assertEquals(1, tx.tools().deleteByIds(List.of(chain.toolId())));
          });
      listener.assertSilent();

      // 来源调用已不存在，不再有依据定点失效任何根，也不退化为空 payload。
      store.transaction(tx -> tx.work().complete(claim));
      listener.assertSilent();
    }
  }

  // ---------------- fixture ----------------

  private record SessionRoot(Long sessionId, Long rootEntryId) {}

  private record ToolChain(Long turnStartId, Long threadId, Long toolId, Long modelId) {}

  private record ToolSpec(
      ModelRequestSpec request, ProviderResponse response, ToolCall call, ToolBinding binding) {}

  private enum ToolKind {
    BASH,
    ASK_USER
  }

  /** 新建独立 Session 与其 ROOT Entry，作为执行树根链的起点。 */
  private static SessionRoot seedSessionRoot(HarnessStore store) {
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          tx.sessions().insert(session(sessionId));
          tx.entries().insert(rootEntry(rootEntryId, sessionId));
          return new SessionRoot(sessionId, rootEntryId);
        });
  }

  /**
   * 在既有 Session 内新建 Thread 并挂上 TURN_START -> USER -> ASSISTANT 链、终止模型与单个 READY 工具调用。
   *
   * <p>{@code parentThreadId} 为 null 时创建执行根；否则父 Thread 已提交，本事务先锁父再加子 Thread 锁，符合同阶升序加锁约束。
   */
  private static ToolChain seedToolChain(
      HarnessStore store, SessionRoot root, Long parentThreadId, Long rootThreadId, ToolKind kind) {
    return seedToolChain(store, root, parentThreadId, rootThreadId, kind, false);
  }

  private static ToolChain seedToolChain(
      HarnessStore store,
      SessionRoot root,
      Long parentThreadId,
      Long rootThreadId,
      ToolKind kind,
      boolean leaveModelRunning) {
    ToolSpec spec = toolSpec(kind);
    return store.transaction(
        tx -> {
          Long sessionId = root.sessionId();
          Long turnStartId = tx.nextId();
          Long userEntryId = tx.nextId();
          Long assistantEntryId = tx.nextId();
          Long modelId = tx.nextId();
          Long threadId = tx.nextId();
          Long toolId = tx.nextId();
          if (parentThreadId != null) {
            tx.threads().lock(parentThreadId).orElseThrow();
          }
          tx.entries()
              .insert(
                  new Entry(
                      turnStartId,
                      sessionId,
                      root.rootEntryId(),
                      resolvedTurnStartPayload(threadId),
                      T1));
          tx.entries()
              .insert(new Entry(userEntryId, sessionId, turnStartId, userMessagePayload(), T1));
          tx.entries()
              .insert(
                  new Entry(
                      assistantEntryId,
                      sessionId,
                      userEntryId,
                      mappedAssistant(spec.request(), spec.response(), T1),
                      T1));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      parentThreadId,
                      turnStartId,
                      null,
                      "main",
                      parentThreadId == null ? threadId : rootThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      1L,
                      T0,
                      T0));
          tx.threads().lock(threadId).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
                      threadId,
                      turnStartId,
                      turnStartId,
                      spec.request(),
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
          ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(model.markRunning(T1));
          if (!leaveModelRunning) {
            model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
            builtin(store, tx)
                .updateModelInvocation(
                    model.succeed(spec.response(), model.streamCheckpoint(), T1));
            model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
            builtin(store, tx).updateModelInvocation(model.attachResultEntry(assistantEntryId, T1));
          }
          tx.tools()
              .insert(
                  List.of(
                      new ToolInvocation(
                          toolId,
                          threadId,
                          turnStartId,
                          assistantEntryId,
                          0,
                          spec.call(),
                          spec.binding(),
                          ToolInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          T1,
                          T1,
                          null)));
          return new ToolChain(turnStartId, threadId, toolId, modelId);
        });
  }

  private static ToolSpec toolSpec(ToolKind kind) {
    if (kind == ToolKind.BASH) {
      return new ToolSpec(
          succeededRequest(), assistantResponse("call-1"), toolCall("call-1"), hostBinding());
    }
    return new ToolSpec(
        askUserRequest(),
        askUserResponse("call-1"),
        new ToolCall("call-1", "ask_user", ASK_USER_QUESTIONNAIRE),
        askUserBinding());
  }

  /** 只插入一个 Thread 行（head 指向既有 Entry），用于观察纯 Thread 写入口的失效信号。 */
  private static ThreadState plainThread(
      Long threadId, Long sessionId, Long parentThreadId, Long headEntryId) {
    return new ThreadState(
        threadId,
        sessionId,
        parentThreadId,
        headEntryId,
        null,
        "child",
        parentThreadId,
        null,
        ThreadKind.SUBAGENT,
        null,
        ThreadExecutionControl.RUNNABLE,
        0L,
        1L,
        1L,
        T0,
        T0);
  }

  private static ToolInvocation updateTool(
      HarnessStore store, Long toolId, UnaryOperator<ToolInvocation> transition) {
    return store.transaction(
        tx -> {
          ToolInvocation current = tx.tools().lock(toolId).orElseThrow();
          ToolInvocation next = transition.apply(current);
          tx.tools().update(List.of(next));
          return next;
        });
  }

  private static void requestEnvironmentWork(
      HarnessStore store, Long threadId, WorkTarget target, EnvironmentId environment) {
    inTransaction(
        store,
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          tx.work().request(target, environment);
        });
  }

  private static String snapshotNotification(Long threadId) {
    return SNAPSHOT_CHANNEL + "|" + threadId;
  }

  private static String treeNotification(Long rootThreadId) {
    return TREE_CHANNEL + "|" + rootThreadId;
  }

  private static String interactionNotification(Long rootThreadId) {
    return INTERACTION_CHANNEL + "|" + rootThreadId;
  }

  private static void seedEnvironmentConnection(
      JdbcTemplate jdbc, EnvironmentId environment, UUID node) {
    Long ownerId = EnvironmentTestFixtures.insertOwner(jdbc);
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, description, registration_token_hash, config, version)
        values (?, ?, ?, null, encode(sha256(convert_to(?, 'UTF8')), 'hex'),
            '{}'::jsonb, 0)
        on conflict (id) do nothing
        """,
        environment.value(),
        ownerId,
        "env-" + environment.value().toString(),
        "token-" + environment.value());
    jdbc.update(
        """
        insert into environment_connection
            (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation,
             daemon_public_key, status, ready_metadata, last_seen_at, lease_until)
        values (?, ?, gen_random_uuid(), gen_random_uuid(), gen_random_uuid(),
            decode(repeat('01', 32), 'hex'), 'READY', '{}'::jsonb, statement_timestamp(),
            statement_timestamp() + interval '60 seconds')
        on conflict (environment_id) do update
        set cluster_node_id = excluded.cluster_node_id,
            daemon_instance_id = excluded.daemon_instance_id,
            route_generation = excluded.route_generation,
            daemon_public_key = excluded.daemon_public_key,
            status = excluded.status,
            ready_metadata = excluded.ready_metadata,
            last_seen_at = excluded.last_seen_at,
            lease_until = excluded.lease_until
        """,
        environment.value(),
        node);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("latch wait timed out");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("latch wait interrupted", error);
    }
  }

  /** LISTEN 指定 Harness 失效 channel 的独立连接，按 {@code channel|payload} 收集提交后投递的通知。 */
  private static final class InvalidationListener implements AutoCloseable {

    private final Connection connection;
    private final PGConnection notifications;

    private InvalidationListener(Connection connection, PGConnection notifications) {
      this.connection = connection;
      this.notifications = notifications;
    }

    static InvalidationListener openTreeAndInteractions(DataSource dataSource) throws SQLException {
      return open(dataSource, List.of(TREE_CHANNEL, INTERACTION_CHANNEL));
    }

    static InvalidationListener openSnapshotsAndTree(DataSource dataSource) throws SQLException {
      return open(dataSource, List.of(SNAPSHOT_CHANNEL, TREE_CHANNEL));
    }

    static InvalidationListener openThreadSnapshots(DataSource dataSource) throws SQLException {
      return open(dataSource, List.of(SNAPSHOT_CHANNEL));
    }

    private static InvalidationListener open(DataSource dataSource, List<String> channels)
        throws SQLException {
      Connection connection = dataSource.getConnection();
      try {
        connection.setAutoCommit(true);
        try (Statement statement = connection.createStatement()) {
          for (String channel : channels) {
            statement.execute("LISTEN " + channel);
          }
        }
        return new InvalidationListener(connection, connection.unwrap(PGConnection.class));
      } catch (Throwable error) {
        try (connection) {
          throw error;
        }
      }
    }

    /** 断言收到且只收到给定通知集合（顺序无关）。 */
    void expectExactly(String... expected) throws SQLException {
      Set<String> expectedSet = Set.of(expected);
      Set<String> actual = new LinkedHashSet<>();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (System.nanoTime() < deadline && !actual.containsAll(expectedSet)) {
        drain(actual, 500);
      }
      // 期望集合已满足后再短促排空一次，避免同一提交的后续消息落入下一次断言。
      drain(actual, 200);
      assertEquals(expectedSet, actual, "unexpected Harness notification set");
    }

    /** 断言在等待窗口内没有收到任何通知。 */
    void assertSilent() throws SQLException {
      Set<String> actual = new LinkedHashSet<>();
      drain(actual, 500);
      assertTrue(actual.isEmpty(), () -> "expected no notification but received " + actual);
    }

    private void drain(Set<String> sink, int timeoutMillis) throws SQLException {
      PGNotification[] batch = notifications.getNotifications(timeoutMillis);
      if (batch != null) {
        for (PGNotification notification : batch) {
          sink.add(notification.getName() + "|" + notification.getParameter());
        }
      }
    }

    @Override
    public void close() throws SQLException {
      connection.close();
    }
  }
}
