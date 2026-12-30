package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.mappedAssistant;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantResponse;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.privateStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.generation.GenerationProjection;
import fun.fengwk.kkstudio.harness.api.generation.GenerationStatus;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelAttemptFailure;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalStepCheckpoint;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;

import javax.sql.DataSource;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 追帧准入窄查询 {@code generationAttempt} 与原完整快照 {@code generation} 投影的真实 PG17 对照回归测试。 */
class PostgresqlGenerationAttemptTest {

  private HarnessStore store;
  private JdbcTemplate jdbc;
  private HarnessRuntime builtinRuntime;

  @BeforeEach
  void setUp() {
    PostgresqlHarnessStoreFixture.reset();
    DataSource dataSource = PostgresqlHarnessStoreFixture.dataSource();
    store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            new DataSourceTransactionManager(dataSource),
            PostgresqlHarnessStoreFixture.idGenerator(),
            PostgresqlHarnessStoreFixture.notificationBus(dataSource),
            List.of(PostgresqlLocalTurnStorage.factory()));
    jdbc = new JdbcTemplate(dataSource);
    builtinRuntime =
        new HarnessRuntime(
            store, builtinRegistry(store, (threadId, sessionId, path, prep) -> null), () -> null);
  }

  @Test
  void builtinNarrowAttemptMatchesSnapshotAcrossStatusesRetriesResultsAndHeadMoves() {
    // READY 无失败记录
    Long readyModel = nextFixtureId();
    Seed readySeed = seedBuiltinModel(readyModel);
    assertAttemptMatches(builtinRuntime, readySeed.threadId(), GenerationStatus.READY, readyModel);

    // RUNNING
    Long runningModel = nextFixtureId();
    Seed runningSeed = seedBuiltinModel(runningModel);
    String requestedAt = "select requested_at from builtin_model_invocation where id = ?";
    assertNull(jdbc.queryForObject(requestedAt, Timestamp.class, runningModel));
    updateModel(runningModel, model -> model.markRunning(T2));
    assertEquals(
        Timestamp.from(T2), jdbc.queryForObject(requestedAt, Timestamp.class, runningModel));
    assertAttemptMatches(
        builtinRuntime, runningSeed.threadId(), GenerationStatus.RUNNING, runningModel);

    // READY + 非空 failedAttempts -> WAITING_RETRY
    Long retryModel = nextFixtureId();
    Seed retrySeed = seedBuiltinModel(retryModel);
    store.transaction(
        tx -> {
          var model = builtin(store, tx).lockModelInvocation(retryModel).orElseThrow();
          ModelInvocation running = model.markRunning(T1);
          builtin(store, tx).updateModelInvocation(running);
          ModelAttemptFailure failure =
              new ModelAttemptFailure(
                  running.attempt(),
                  1L,
                  "partial",
                  "",
                  ModelSelection.model(101L, "v1"),
                  T1,
                  new ModelInvocationError(ProviderErrorKind.TRANSIENT, "transient"),
                  T2,
                  T2.plusSeconds(1));
          builtin(store, tx).updateModelInvocation(running.retryReady(failure, T2));
          return null;
        });
    assertAttemptMatches(
        builtinRuntime, retrySeed.threadId(), GenerationStatus.WAITING_RETRY, retryModel);

    // FAILED（无结果 Entry，head 仍在 requestHead）
    Long failedModel = nextFixtureId();
    Seed failedSeed = seedBuiltinModel(failedModel);
    updateModel(
        failedModel,
        model ->
            model.fail(new ModelInvocationError(ProviderErrorKind.INVALID_REQUEST, "bad"), T2));
    assertAttemptMatches(
        builtinRuntime, failedSeed.threadId(), GenerationStatus.FAILED, failedModel);

    // CANCELLED
    Long cancelledModel = nextFixtureId();
    Seed cancelledSeed = seedBuiltinModel(cancelledModel);
    updateModel(
        cancelledModel,
        model -> model.cancel(new ModelInvocationError(ProviderErrorKind.CANCELLED, "cancel"), T2));
    assertAttemptMatches(
        builtinRuntime, cancelledSeed.threadId(), GenerationStatus.CANCELLED, cancelledModel);

    // UNKNOWN -> BLOCKED
    Long unknownModel = nextFixtureId();
    Seed unknownSeed = seedBuiltinModel(unknownModel);
    store.transaction(
        tx -> {
          ModelInvocation running =
              builtin(store, tx).lockModelInvocation(unknownModel).orElseThrow().markRunning(T1);
          builtin(store, tx).updateModelInvocation(running);
          ModelInvocation fresh =
              builtin(store, tx).lockModelInvocation(unknownModel).orElseThrow();
          builtin(store, tx)
              .updateModelInvocation(
                  fresh.unknown(
                      new ModelInvocationError(ProviderErrorKind.TRANSIENT, "unknown"),
                      fresh.streamCheckpoint(),
                      T2));
          return null;
        });
    assertAttemptMatches(
        builtinRuntime, unknownSeed.threadId(), GenerationStatus.BLOCKED, unknownModel);

    // SUCCEEDED 且 resultEntryId 已写入：窄查询与原快照投影都不再返回 live generation
    Long succeededModel = nextFixtureId();
    Seed succeededSeed = seedBuiltinModel(succeededModel);
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(succeededSeed.threadId()).orElseThrow();
          Long assistantResult = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistantResult,
                      thread.sessionId(),
                      succeededSeed.userId(),
                      mappedAssistant(modelRequest(), assistantResponse(), T1),
                      T2));
          tx.threads().update(thread.advanceHead(assistantResult, T2));
          ModelInvocation running =
              builtin(store, tx).lockModelInvocation(succeededModel).orElseThrow().markRunning(T1);
          builtin(store, tx).updateModelInvocation(running);
          ModelInvocation active =
              builtin(store, tx).lockModelInvocation(succeededModel).orElseThrow();
          ModelInvocation succeeded =
              active.succeed(assistantResponse(), active.streamCheckpoint(), T1);
          builtin(store, tx).updateModelInvocation(succeeded);
          ModelInvocation done =
              builtin(store, tx).lockModelInvocation(succeededModel).orElseThrow();
          builtin(store, tx).updateModelInvocation(done.attachResultEntry(assistantResult, T2));
          return null;
        });
    assertAttemptMatches(builtinRuntime, succeededSeed.threadId(), null, null);

    // head 已前移离开 requestHeadEntryId，即使 RUNNING 且未产出结果也不准入
    Long movedModel = nextFixtureId();
    Seed movedSeed = seedBuiltinModel(movedModel);
    updateModel(movedModel, model -> model.markRunning(T1));
    store.transaction(
        tx -> {
          ThreadState current = tx.threads().lock(movedSeed.threadId()).orElseThrow();
          Long notice = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      notice,
                      current.sessionId(),
                      current.headEntryId(),
                      new NotificationPayload(
                          UUID.randomUUID(),
                          NotificationKind.JOB_WAIT_REMINDER,
                          movedSeed.threadId(),
                          null,
                          new JobWaitReminder(
                              1,
                              List.of(
                                  new JobWaitReminder.Item("job", JobKind.SHELL, 9, "Shell job")))),
                      T2));
          tx.threads().update(current.advanceHead(notice, T2));
          return null;
        });
    assertAttemptMatches(builtinRuntime, movedSeed.threadId(), null, null);
  }

  @Test
  void localNarrowAttemptMatchesSnapshotAcrossJournalStatesAndMultipleOpenRuns() {
    EnvironmentId env = EnvironmentId.of(nextFixtureId());
    seedEnvironment(env.value());
    HarnessRuntime localRuntime =
        new HarnessRuntime(
            store,
            new DriverRegistry(new LocalAgentDriver(mock(LocalTurnWorker.class))),
            () -> null);

    // 1. 无 stop 且有 openStep
    Long activeRun = TestIds.id(108086391056891905L);
    var seed = seedLocalTurn(store, env, activeRun);
    setJournal(activeRun, journal(true, null));
    assertAttemptMatches(localRuntime, seed.threadId(), GenerationStatus.RUNNING, activeRun);

    // 2. stop 为 JSON 布尔 true
    setJournal(activeRun, journal(true, Boolean.TRUE));
    assertAttemptMatches(localRuntime, seed.threadId(), null, null);

    // 3. stop 为 JSON 字符串 "true"
    setJournal(activeRun, journal(true, "true"));
    assertAttemptMatches(localRuntime, seed.threadId(), null, null);

    // 4. 缺少 openStep（即使未 stop）
    setJournal(activeRun, journal(false, Boolean.FALSE));
    assertAttemptMatches(localRuntime, seed.threadId(), null, null);
    setJournal(activeRun, journal(false, null));
    assertAttemptMatches(localRuntime, seed.threadId(), null, null);

    // 5. stop 为字符串 "false" 视为未停止
    setJournal(activeRun, journal(true, "false"));
    assertAttemptMatches(localRuntime, seed.threadId(), GenerationStatus.RUNNING, activeRun);

    // 6. 多个打开的回合：按 openTurns 的 id 顺序跳过无 openStep、布尔 stop、字符串 stop 后选中首个有效 run
    Long firstUnstopped = TestIds.id(19L);
    insertOpenRunRow(seed.threadId(), insertSiblingStart(seed), "10", env, journal(false, null));
    insertOpenRunRow(
        seed.threadId(), insertSiblingStart(seed), "11", env, journal(true, Boolean.TRUE));
    insertOpenRunRow(seed.threadId(), insertSiblingStart(seed), "12", env, journal(true, "true"));
    insertOpenRunRow(
        seed.threadId(),
        insertSiblingStart(seed),
        firstUnstopped.toString(),
        env,
        journal(true, Boolean.FALSE));
    insertOpenRunRow(
        seed.threadId(),
        insertSiblingStart(seed),
        Long.toString(Long.MAX_VALUE),
        env,
        journal(true, null));
    assertAttemptMatches(localRuntime, seed.threadId(), GenerationStatus.RUNNING, firstUnstopped);

    // 7. 全部未终止行均 stop / 无 openStep 时两者均为空
    jdbc.update("delete from local_execution where id = ?", firstUnstopped);
    jdbc.update("delete from local_execution where id = ?", Long.MAX_VALUE);
    setJournal(activeRun, journal(true, true));
    assertAttemptMatches(localRuntime, seed.threadId(), null, null);
  }

  private Seed seedBuiltinModel(Long modelId) {
    var baseline = seedThreadBaseline(store);
    return store.transaction(
        tx -> {
          Long sessionId = baseline.sessionId();
          Long threadId = baseline.threadId();
          Long startId = tx.nextId();
          Long userId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      sessionId,
                      baseline.rootEntryId(),
                      resolvedTurnStartPayload(threadId),
                      T1));
          tx.entries().insert(new Entry(userId, sessionId, startId, userMessagePayload(), T1));
          ThreadState locked = tx.threads().lock(threadId).orElseThrow();
          tx.threads().update(locked.advanceHead(userId, T1));
          builtin(store, tx)
              .insertModelInvocation(
                  new ModelInvocation(
                      modelId,
                      threadId,
                      startId,
                      userId,
                      modelRequest(),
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
          return new Seed(threadId, startId, userId);
        });
  }

  private interface ModelUpdate {
    ModelInvocation apply(ModelInvocation model);
  }

  private void updateModel(Long modelId, ModelUpdate update) {
    store.transaction(
        tx -> {
          ModelInvocation model = builtin(store, tx).lockModelInvocation(modelId).orElseThrow();
          builtin(store, tx).updateModelInvocation(update.apply(model));
          return null;
        });
  }

  private void setJournal(Long runId, String json) {
    jdbc.update("update local_execution set journal = cast(? as jsonb) where id = ?", json, runId);
  }

  private Long insertSiblingStart(LocalTurnStoreTestSupport.Seed seed) {
    Long id = nextFixtureId();
    store.transaction(
        tx -> {
          ThreadState threadState = tx.threads().lock(seed.threadId()).orElseThrow();
          Long rootId = tx.entries().findRoot(threadState.sessionId()).orElseThrow().id();
          tx.entries()
              .insert(
                  new Entry(
                      id,
                      threadState.sessionId(),
                      rootId,
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          ((TurnStartPayload)
                                  tx.entries().find(seed.start()).orElseThrow().payload())
                              .settings(),
                          threadState.id()),
                      T1));
          return null;
        });
    return id;
  }

  private void insertOpenRunRow(
      Long threadId, Long startEntryId, String rowId, EnvironmentId env, String journal) {
    store.transaction(
        tx -> {
          tx.threads().lock(threadId).orElseThrow();
          Long sessionId = tx.threads().find(threadId).orElseThrow().sessionId();
          privateStore(tx)
              .insert(
                  new LocalExecutionStore.Execution(
                      Long.valueOf(rowId),
                      sessionId,
                      threadId,
                      startEntryId,
                      env.value(),
                      "{}",
                      journal,
                      null,
                      null,
                      false,
                      null,
                      0,
                      null,
                      null,
                      null,
                      null));
          return null;
        });
  }

  private static String journal(boolean openStep, Object stop) {
    LocalStepCheckpoint base = LocalStepCheckpoint.initial();
    LocalStepCheckpoint checkpoint =
        openStep
            ? new LocalStepCheckpoint(
                base.streamEpoch(),
                base.lastSeq(),
                base.gapSeen(),
                base.lastClosedStep(),
                base.pendingInputs(),
                base.receiptSinceClose(),
                base.waiting(),
                base.pendingClose(),
                base.question(),
                new LocalStepCheckpoint.OpenStep(1, null, Map.of(), false),
                base.liveJobs(),
                base.pendingReceipts(),
                base.nativeSession(),
                base.ended(),
                base.lastContinues(),
                base.realigning(),
                base.allowStepJump(),
                base.uncertainInputs())
            : base;
    ObjectNode root = HarnessJson.STRICT_DECIMAL.createObjectNode();
    root.set("checkpoint", checkpoint.toJson());
    if (stop != null) {
      root.set("stop", HarnessJson.STRICT_DECIMAL.valueToTree(stop));
    }
    return root.toString();
  }

  private static void assertAttemptMatches(
      HarnessRuntime runtime, Long threadId, GenerationStatus expectedStatus, Long expectedId) {
    GenerationProjection generation = runtime.getCurrentThreadSnapshot(threadId).generation();
    var attempt = runtime.generationAttempt(threadId);
    if (expectedStatus == null) {
      assertNull(generation, "snapshot generation should be null for thread " + threadId);
      assertTrue(attempt.isEmpty(), "narrow attempt should be empty: " + attempt);
      return;
    }
    assertNotNull(generation, "snapshot generation should be present");
    assertTrue(attempt.isPresent(), "narrow attempt should be present");
    assertEquals(generation.generationId(), attempt.orElseThrow().generationId());
    assertEquals(generation.attempt(), attempt.orElseThrow().attempt());
    assertEquals(generation.status(), attempt.orElseThrow().status());
    assertEquals(expectedStatus, generation.status());
    if (expectedId != null) {
      assertEquals(expectedId, generation.generationId());
    }
  }

  private record Seed(Long threadId, Long startId, Long userId) {}
}
