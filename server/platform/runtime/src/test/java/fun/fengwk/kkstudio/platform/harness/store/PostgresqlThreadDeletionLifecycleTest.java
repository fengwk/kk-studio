package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.insertChildEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolInvocation;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.generation.GenerationAttempt;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.TurnBaseline;
import fun.fengwk.kkstudio.harness.spi.driver.AgentDriver;
import fun.fengwk.kkstudio.harness.spi.driver.DriverApplied;
import fun.fengwk.kkstudio.harness.spi.driver.DriverCommit;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStopResult;
import fun.fengwk.kkstudio.harness.spi.driver.DriverStorage;
import fun.fengwk.kkstudio.harness.spi.driver.LockedDriverState;
import fun.fengwk.kkstudio.harness.spi.driver.ManualCompaction;
import fun.fengwk.kkstudio.harness.spi.driver.TurnResolution;
import fun.fengwk.kkstudio.harness.spi.store.DriverThreadDeletion;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Thread 深删的 Driver 生命周期：多个 Driver 的私有行在 Work 与 ToolInvocation 之后、Thread 之前删除。 */
class PostgresqlThreadDeletionLifecycleTest {

  private static final WorkTargetType ALPHA_WORK_TYPE =
      WorkTargetType.driver("ALPHA_STATE", false, 3);
  private static final WorkTargetType BETA_WORK_TYPE =
      WorkTargetType.driver("BETA_STATE", false, 4);
  private static final String ALPHA_TABLE = "harness_test_alpha_thread_state";
  private static final String BETA_TABLE = "harness_test_beta_thread_state";

  @Test
  void allDriverRowsAreDeletedAfterWorkAndToolsButBeforeThread() {
    PostgresqlHarnessStoreFixture.reset();
    var alpha = new TestDriver("alpha", ALPHA_WORK_TYPE, ALPHA_TABLE);
    var beta = new TestDriver("beta", BETA_WORK_TYPE, BETA_TABLE);
    HarnessStore store = createStore(List.of(alpha, beta));
    createDriverTables(store);
    TurnBaseline baseline = seedTurnBaseline(store);
    var request = succeededRequest();
    var response = assistantResponse("call-1");
    UUID userEntryId =
        insertChildEntry(
            store, baseline.sessionId(), baseline.turnStartEntryId(), userMessagePayload());
    UUID assistantEntryId =
        insertChildEntry(
            store, baseline.sessionId(), userEntryId, mappedAssistant(request, response, T1));
    UUID modelId = id(100L);
    UUID toolId = id(101L);
    UUID alphaStateId = id(102L);
    UUID betaStateId = id(103L);
    WorkTarget threadWork = new WorkTarget(WorkTargetType.THREAD, baseline.threadId());
    WorkTarget modelWork = new WorkTarget(BuiltinWorkType.MODEL, modelId);
    WorkTarget toolWork = new WorkTarget(WorkTargetType.TOOL, toolId);
    WorkTarget alphaWork = new WorkTarget(ALPHA_WORK_TYPE, alphaStateId);
    WorkTarget betaWork = new WorkTarget(BETA_WORK_TYPE, betaStateId);

    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId()).orElseThrow();
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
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
          tx.tools()
              .insert(
                  List.of(
                      toolInvocation(
                          toolId,
                          baseline.threadId(),
                          baseline.turnStartEntryId(),
                          assistantEntryId,
                          0,
                          "call-1",
                          ToolInvocationStatus.READY,
                          T1)));
          insertDriverState(tx, ALPHA_TABLE, alphaStateId, baseline.threadId());
          insertDriverState(tx, BETA_TABLE, betaStateId, baseline.threadId());
          tx.work().request(threadWork);
          tx.work().request(modelWork);
          tx.work().request(toolWork);
          tx.work().request(alphaWork);
          tx.work().request(betaWork);
          return null;
        });

    // seedTurnBaseline selects builtin, but deletion must still collect every installed Driver's
    // state.
    DriverRegistry registry =
        new DriverRegistry(
            List.of(
                new BuiltinAgentDriver(
                    (threadId, rootSessionId, path, preparation, preparationJson) -> null,
                    mock(ModelProcessor.class)),
                alpha,
                beta));
    AtomicBoolean driverDeleteCalled = new AtomicBoolean();
    DriverThreadDeletion deletion =
        new DriverThreadDeletion() {
          @Override
          public List<WorkTarget> lockForDeletion(
              HarnessStore.Transaction tx, List<UUID> threadIds) {
            return registry.lockForDeletion(tx, threadIds);
          }

          @Override
          public void deleteLocked(
              HarnessStore.Transaction tx,
              List<UUID> threadIds,
              List<WorkTarget> lockedWorkTargets) {
            // 第二阶段开始时，所有 Driver Work 和工具已删；所有私有行与 Thread 仍存在。
            assertTrue(tx.work().find(threadWork).isEmpty());
            assertTrue(tx.work().find(modelWork).isEmpty());
            assertTrue(tx.work().find(toolWork).isEmpty());
            assertTrue(tx.work().find(alphaWork).isEmpty());
            assertTrue(tx.work().find(betaWork).isEmpty());
            assertTrue(tx.tools().find(toolId).isEmpty());
            assertTrue(builtin(store, tx).findModelInvocation(modelId).isPresent());
            assertTrue(alpha.exists(tx, alphaStateId));
            assertTrue(beta.exists(tx, betaStateId));
            assertTrue(tx.threads().find(baseline.threadId()).isPresent());

            registry.deleteLocked(tx, threadIds, lockedWorkTargets);

            assertFalse(alpha.exists(tx, alphaStateId));
            assertFalse(beta.exists(tx, betaStateId));
            assertTrue(tx.threads().find(baseline.threadId()).isPresent());
            driverDeleteCalled.set(true);
          }
        };

    int deleted =
        store.transaction(
            tx -> {
              tx.threads().lockTree(baseline.threadId());
              tx.threads().lock(baseline.threadId()).orElseThrow();
              return tx.threads().delete(List.of(baseline.threadId()), deletion);
            });

    assertEquals(1, deleted);
    assertTrue(driverDeleteCalled.get());
    assertFalse(store.transaction(tx -> tx.threads().find(baseline.threadId())).isPresent());
    assertFalse(
        store.transaction(tx -> builtin(store, tx).findModelInvocation(modelId)).isPresent());
    assertFalse(store.transaction(tx -> tx.tools().find(toolId)).isPresent());
    assertFalse(store.transaction(tx -> tx.work().find(threadWork)).isPresent());
    assertFalse(store.transaction(tx -> tx.work().find(modelWork)).isPresent());
    assertFalse(store.transaction(tx -> tx.work().find(toolWork)).isPresent());
    assertFalse(store.transaction(tx -> tx.work().find(alphaWork)).isPresent());
    assertFalse(store.transaction(tx -> tx.work().find(betaWork)).isPresent());
  }

  private static PostgresqlBuiltinHarnessStore createStore(List<TestDriver> drivers) {
    List<PostgresqlDriverStorageFactory> factories =
        drivers.stream().map(TestDriver::factory).toList();
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    return new PostgresqlBuiltinHarnessStore(
        dataSource,
        new DataSourceTransactionManager(dataSource),
        PostgresqlHarnessStoreFixture.idGenerator(),
        PostgresqlHarnessStoreFixture.notificationBus(dataSource),
        factories);
  }

  private static void createDriverTables(HarnessStore store) {
    store.transaction(
        tx -> {
          var postgres = (PostgresqlHarnessTransaction) tx;
          postgres.updateJdbc(
              "create table "
                  + ALPHA_TABLE
                  + " (id uuid primary key, thread_id uuid not null references harness_thread(id) on delete restrict)");
          postgres.updateJdbc(
              "create table "
                  + BETA_TABLE
                  + " (id uuid primary key, thread_id uuid not null references harness_thread(id) on delete restrict)");
          return null;
        });
  }

  private static void insertDriverState(
      HarnessStore.Transaction tx, String table, UUID stateId, UUID threadId) {
    ((PostgresqlHarnessTransaction) tx)
        .updateJdbc("insert into " + table + " (id, thread_id) values (?, ?)", stateId, threadId);
  }

  private static final class TestDriver implements AgentDriver {
    private final String id;
    private final WorkTargetType workType;
    private final String table;

    private TestDriver(String id, WorkTargetType workType, String table) {
      this.id = id;
      this.workType = workType;
      this.table = table;
    }

    private PostgresqlDriverStorageFactory factory() {
      return new PostgresqlDriverStorageFactory(
          id, Set.of(workType), tx -> new TestDriverStorage(tx, table));
    }

    private List<WorkTarget> lockForDeletion(DriverStorage storage, List<UUID> threadIds) {
      var view = storage.privateStorage(TestDriverStorage.class);
      List<WorkTarget> targets = new ArrayList<>();
      for (UUID threadId : threadIds) {
        targets.addAll(
            view.lockThread(threadId).stream().map(id -> new WorkTarget(workType, id)).toList());
      }
      return targets;
    }

    private void deleteLocked(DriverStorage storage, List<UUID> threadIds) {
      storage.privateStorage(TestDriverStorage.class).deleteThreads(threadIds);
    }

    private boolean exists(HarnessStore.Transaction tx, UUID id) {
      return view(tx).workTargetExists(id);
    }

    private TestDriverStorage view(HarnessStore.Transaction tx) {
      return (TestDriverStorage) ((PostgresqlHarnessTransaction) tx).driverStorage(id);
    }

    @Override
    public String id() {
      return id;
    }

    @Override
    public ManualCompaction manualCompaction() {
      return ManualCompaction.IDLE_SUMMARY;
    }

    @Override
    public void validateSettings(String settingsJson) {}

    @Override
    public List<WorkTarget> lockThreadStateForDeletion(
        DriverStorage storage, List<UUID> threadIds) {
      return lockForDeletion(storage, threadIds);
    }

    @Override
    public void deleteLockedThreadState(
        DriverStorage storage, List<UUID> threadIds, List<WorkTarget> lockedWorkTargets) {
      deleteLocked(storage, threadIds);
    }

    @Override
    public TurnResolution resolveTurn(
        UUID rootSessionId,
        ThreadState thread,
        EntryPath candidatePath,
        CompactionPreparation preparation,
        String preparationJson) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<GenerationAttempt> generationAttempt(
        DriverStorage storage, ThreadState thread, UUID turnStartEntryId) {
      return Optional.empty();
    }

    @Override
    public LockedDriverState readState(
        DriverStorage storage, ThreadState thread, EntryCurrentState state) {
      throw new UnsupportedOperationException();
    }

    @Override
    public LockedDriverState lockState(
        DriverStorage storage, ThreadState thread, EntryCurrentState state) {
      throw new UnsupportedOperationException();
    }

    @Override
    public DriverApplied applyResponse(
        ThreadState thread, EntryPath path, LockedDriverState state, DriverCommit commit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void completeToolBatch(
        ThreadState thread,
        EntryPath path,
        LockedDriverState state,
        List<ToolInvocation> siblings,
        DriverCommit commit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public DriverStopResult stop(
        ThreadState thread,
        EntryPath path,
        LockedDriverState state,
        DriverCommit commit,
        UUID stopRequestId,
        TurnEndReason reason) {
      throw new UnsupportedOperationException();
    }
  }

  private static final class TestDriverStorage implements PostgresqlDriverWorkStorage {
    private final PostgresqlHarnessTransaction tx;
    private final String table;

    private TestDriverStorage(PostgresqlHarnessTransaction tx, String table) {
      this.tx = tx;
      this.table = table;
    }

    @Override
    public Optional<UUID> workOwner(UUID targetId) {
      return tx.queryOne(
          "select thread_id from " + table + " where id = ?",
          (resultSet, rowNumber) -> resultSet.getObject("thread_id", UUID.class),
          targetId);
    }

    @Override
    public boolean workTargetExists(UUID targetId) {
      return tx.queryForObject(
          "select exists (select 1 from " + table + " where id = ?)", Boolean.class, targetId);
    }

    private List<UUID> lockThread(UUID threadId) {
      return tx.queryList(
          "select id from " + table + " where thread_id = ? order by id for update",
          (resultSet, rowNumber) -> resultSet.getObject("id", UUID.class),
          threadId);
    }

    private void deleteThreads(List<UUID> threadIds) {
      if (!threadIds.isEmpty()) {
        tx.updateJdbc(
            "delete from "
                + table
                + " where thread_id in ("
                + PostgresqlHarnessTransaction.placeholders(threadIds.size())
                + ")",
            threadIds.toArray());
      }
    }
  }
}
