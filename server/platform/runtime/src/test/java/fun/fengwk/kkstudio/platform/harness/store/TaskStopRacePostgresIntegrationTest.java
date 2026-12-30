package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.succeededRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelRequestSpec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 父停止与子结果提交在真实 PostgreSQL 上的两种顺序及无序竞争。 */
class TaskStopRacePostgresIntegrationTest {

  private static final String REQUEST_HASH = CREATION_REQUEST_HASH;

  private final AtomicInteger resolutions = new AtomicInteger();
  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  private static EntryPayload userMessagePayload(String text) {
    return new MessagePayload(AgentMessage.user(text), null, null);
  }

  private record ExecutionTreeFixture(
      Long sessionId,
      Long rootEntryId,
      Long parentHeadEntryId,
      long parentVersion,
      Long parentThreadId,
      Long childThreadId,
      Long turnStartId,
      Long userMsgId,
      Long modelId,
      Long joinInvocationId) {}

  private ExecutionTreeFixture seedParentAndChild() {
    Instant now = T1;
    PostgresqlThreadProcessorTestSupport.AdmittedRoot admitted =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(
            store, runtime, "parent stop fixture");
    TurnIdentity identity = admitted.identity();
    return store.transaction(
        tx -> {
          Long sessionId = admitted.sessionId();
          Long rootEntryId = admitted.rootEntryId();
          Long parentThreadId = admitted.threadId();
          ThreadState parent = tx.threads().find(parentThreadId).orElseThrow();
          TurnIdentity childIdentity =
              new TurnIdentity(
                  tx.nextId(),
                  identity.actorId(),
                  identity.spaceId(),
                  identity.agent(),
                  identity.placement(),
                  identity.delegationPath(),
                  identity.authorizationEpoch());

          Long childThreadId = tx.nextId();
          Long turnStartId = tx.nextId();
          Long userMsgId = tx.nextId();

          tx.entries()
              .insert(
                  new Entry(
                      turnStartId,
                      sessionId,
                      rootEntryId,
                      PostgresqlThreadProcessorTestSupport.resolvedTurnStart(
                          childThreadId, childIdentity),
                      now));
          tx.entries()
              .insert(
                  new Entry(
                      userMsgId, sessionId, turnStartId, userMessagePayload("calculate 1+1"), now));
          tx.threads()
              .insert(
                  new ThreadState(
                      childThreadId,
                      sessionId,
                      parentThreadId,
                      userMsgId,
                      null,
                      "child-thread",
                      parentThreadId,
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      now,
                      now));

          UUID childCommandKey = TestIds.key(tx.nextId());
          UserMessageCommandPayload cmdPayload =
              new UserMessageCommandPayload(
                  AgentMessage.user("calculate 1+1"), childIdentity, null, null);
          ThreadCommand childCmd =
              new ThreadCommand(
                  childThreadId,
                  1L,
                  cmdPayload,
                  childCommandKey,
                  REQUEST_HASH,
                  null,
                  null,
                  null,
                  now);
          tx.commands().insert(List.of(childCmd));
          tx.commands()
              .update(List.of(StoreTestSupport.withConsumedTurnStart(childCmd, turnStartId)));

          Long modelId = tx.nextId();
          ModelRequestSpec request = succeededRequest();
          ModelInvocation model =
              new ModelInvocation(
                  modelId,
                  childThreadId,
                  turnStartId,
                  userMsgId,
                  request,
                  ModelInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  null,
                  List.of(),
                  now,
                  now,
                  null,
                  null);
          builtin(store, tx).insertModelInvocation(model);
          Long joinInvocationId = tx.nextId();
          tx.joins()
              .insert(
                  new ThreadJoin(
                      joinInvocationId,
                      parentThreadId,
                      childThreadId,
                      1L,
                      10,
                      0L,
                      null,
                      null,
                      null,
                      now,
                      now,
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));

          tx.work().request(new WorkTarget(WorkTargetType.THREAD, childThreadId));

          return new ExecutionTreeFixture(
              sessionId,
              rootEntryId,
              parent.headEntryId(),
              parent.version(),
              parentThreadId,
              childThreadId,
              turnStartId,
              userMsgId,
              modelId,
              joinInvocationId);
        });
  }

  private ThreadProcessor createThreadProcessor() {
    TurnResolver resolver =
        (threadId, rootSessionId, path, preparationJson) -> rejectUnexpectedModel();
    return new ThreadProcessor(
        store,
        builtinRegistry(store, resolver),
        new ThreadProcessorConfig(() -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));
  }

  private TurnResolver.Rejected rejectUnexpectedModel() {
    resolutions.incrementAndGet();
    throw new AssertionError("stopped parent must not start another model");
  }

  @Test
  void parentStopCommitsFirst() throws Exception {
    race("STOP_FIRST");
  }

  @Test
  void childCompletionCommitsFirst() throws Exception {
    race("COMPLETE_FIRST");
  }

  @Test
  void concurrentStopAndCompletionTwentyTimes() throws Exception {
    for (int iteration = 0; iteration < 20; iteration++) {
      race("RACE");
    }
  }

  private void race(String order) throws Exception {
    var fixture = seedParentAndChild();
    var childClaim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofSeconds(30), null))
            .orElseThrow();
    var barrier = new CountDownLatch(1);
    var firstCommitted = new CountDownLatch(1);
    var processor = createThreadProcessor();
    try (var executor = Executors.newFixedThreadPool(2)) {
      var stop =
          executor.submit(
              () -> {
                assertTrue(barrier.await(10, TimeUnit.SECONDS));
                if (order.equals("COMPLETE_FIRST")) {
                  assertTrue(firstCommitted.await(10, TimeUnit.SECONDS));
                }
                stopParent(fixture.parentThreadId());
                firstCommitted.countDown();
                return null;
              });
      var complete =
          executor.submit(
              () -> {
                assertTrue(barrier.await(10, TimeUnit.SECONDS));
                if (order.equals("STOP_FIRST")) {
                  assertTrue(firstCommitted.await(10, TimeUnit.SECONDS));
                }
                store.transaction(
                    tx -> {
                      tx.threads().lockTree(fixture.parentThreadId());
                      var child = tx.threads().lock(fixture.childThreadId()).orElseThrow();
                      var found = builtin(store, tx).lockModelInvocation(fixture.modelId());
                      if (found.isEmpty()) {
                        assertEquals(ThreadExecutionControl.STOPPED, child.executionControl());
                        return null;
                      }
                      var model = found.orElseThrow();
                      if (model.status() == ModelInvocationStatus.READY) {
                        var running = model.markRunning(tx.now());
                        builtin(store, tx).updateModelInvocation(running);
                        builtin(store, tx)
                            .updateModelInvocation(
                                running.succeed(
                                    StoreTestSupport.assistantResponse(),
                                    running.streamCheckpoint(),
                                    tx.now()));
                      }
                      return null;
                    });
                processor.process(childClaim);
                firstCommitted.countDown();
                return null;
              });
      barrier.countDown();
      stop.get(20, TimeUnit.SECONDS);
      complete.get(20, TimeUnit.SECONDS);
      for (int step = 0; step < 20; step++) {
        var next =
            store.transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD,
                            UUID.randomUUID(),
                            Duration.ofSeconds(30),
                            null));
        if (next.isEmpty()) {
          break;
        }
        assertEquals(ThreadProcessResult.COMPLETED, processor.process(next.get()));
      }
      assertEquals(
          ThreadRuntimeStatus.IDLE,
          runtime.getThreadSnapshot(fixture.parentThreadId()).runtimeStatus());
      assertEquals(
          ThreadRuntimeStatus.IDLE,
          runtime.getThreadSnapshot(fixture.childThreadId()).runtimeStatus());
      var notifications =
          store.readSnapshot(
              tx ->
                  tx
                      .entries()
                      .loadPath(
                          tx.threads().find(fixture.parentThreadId()).orElseThrow().headEntryId())
                      .entries()
                      .stream()
                      .map(Entry::payload)
                      .filter(NotificationPayload.class::isInstance)
                      .map(NotificationPayload.class::cast)
                      .toList());
      assertEquals(1, notifications.size());
      assertEquals(fixture.joinInvocationId().toString(), notifications.getFirst().job().jobId());
      var status = notifications.getFirst().job().status();
      if (order.equals("STOP_FIRST")) {
        assertEquals(JobStatus.CANCELLED, status);
      } else if (order.equals("COMPLETE_FIRST")) {
        assertEquals(JobStatus.COMPLETED, status);
      } else {
        assertTrue(status == JobStatus.CANCELLED || status == JobStatus.COMPLETED);
      }
      assertEquals(0, resolutions.get());
      var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind in ('THREAD','TOOL','MODEL')",
              Integer.class));
    }
  }

  private void stopParent(Long parent) {
    UUID request = UUID.randomUUID();
    var state = runtime.getThreadSnapshot(parent).thread();
    try {
      runtime.stopTurn(
          TurnControlCommands.stop(runtime, new StopCommand(parent, request, state.version())));
    } catch (DomainException conflict) {
      assertEquals(HarnessConflictReason.STALE_VERSION.name(), conflict.reason());
      state = runtime.getThreadSnapshot(parent).thread();
      runtime.stopTurn(
          TurnControlCommands.stop(runtime, new StopCommand(parent, request, state.version())));
    }
  }
}
