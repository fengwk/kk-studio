package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.join.RunningToolCall;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskReceipt;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRejectedException;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskRequest;
import fun.fengwk.kkstudio.harness.api.join.SubagentTaskStart;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.Session;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.tool.builtin.subagent.SubagentConfig;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntime;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRuntimeReader;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTaskRunner;
import fun.fengwk.kkstudio.platform.harness.task.SubagentTurnAdmission;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/** 真实 PostgreSQL 上任务创建入口的并发语义，使用闩门控制时序，不使用固定休眠。 */
class PostgresqlTaskCreationConcurrencyTest {

  private static final Long AGENT_ID = nextFixtureId();

  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  @Test
  void concurrentSameInvocationSubagentCreatesOneThreadCommandAndJoin() throws Exception {
    var parent = seedThreadBaseline(store);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            nextFixtureId(),
            parent.threadId(),
            "subagent prompt",
            "agent",
            null,
            "Task title",
            "call-1",
            nextFixtureId());
    Long expectedChild = request.childThreadId();

    CountDownLatch firstInputEntered = new CountDownLatch(1);
    CountDownLatch releaseFirstInput = new CountDownLatch(1);
    AtomicInteger inputCalls = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<SubagentTaskReceipt> first =
          pool.submit(
              () ->
                  runtime.startSubagentTask(
                      subagentStart(
                          request,
                          parent.rootEntryId(),
                          (thread, epoch) -> {
                            if (inputCalls.incrementAndGet() == 1) {
                              firstInputEntered.countDown();
                              await(releaseFirstInput);
                            }
                            return new UserMessageCommandPayload(
                                AgentMessage.user(request.prompt()));
                          })));
      assertTrue(firstInputEntered.await(10, TimeUnit.SECONDS));

      Future<SubagentTaskReceipt> second =
          pool.submit(
              () ->
                  runtime.startSubagentTask(
                      subagentStart(
                          request,
                          parent.rootEntryId(),
                          (thread, epoch) -> {
                            inputCalls.incrementAndGet();
                            return new UserMessageCommandPayload(
                                AgentMessage.user(request.prompt()));
                          })));
      releaseFirstInput.countDown();

      SubagentTaskReceipt left = first.get(10, TimeUnit.SECONDS);
      SubagentTaskReceipt right = second.get(10, TimeUnit.SECONDS);
      assertEquals(left, right);
      assertFalse(left.appended());
      assertEquals(expectedChild, left.threadId());
      assertEquals(1, inputCalls.get());
      assertEquals(1, count("harness_thread where id = ?", expectedChild));
      assertEquals(1, count("harness_thread where parent_thread_id = ?", parent.threadId()));
      assertEquals(1, count("harness_thread_command where thread_id = ?", expectedChild));
      assertEquals(1, count("harness_thread_join where invocation_id = ?", request.invocationId()));
    } finally {
      releaseFirstInput.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void laterResumeDelegationAppendsToConcurrentlyStartedJobWithoutNewJoin() throws Exception {
    var parent = seedThreadBaseline(store);
    Long childId = seedIdleSubagent(parent);
    SubagentTaskRequest firstRequest =
        new SubagentTaskRequest(
            nextFixtureId(),
            parent.threadId(),
            "first task",
            null,
            childId,
            "First title",
            "c1",
            null);
    SubagentTaskRequest secondRequest =
        new SubagentTaskRequest(
            nextFixtureId(), parent.threadId(), "follow-up", null, childId, null, "c2", null);

    CountDownLatch firstInputEntered = new CountDownLatch(1);
    CountDownLatch releaseFirstInput = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<SubagentTaskReceipt> first =
          pool.submit(
              () ->
                  runtime.startSubagentTask(
                      subagentStart(
                          firstRequest,
                          parent.rootEntryId(),
                          (thread, epoch) -> {
                            firstInputEntered.countDown();
                            await(releaseFirstInput);
                            return new UserMessageCommandPayload(
                                AgentMessage.user("first task"),
                                TurnControlCommands.identity(
                                    firstRequest.invocationId(),
                                    thread.id(),
                                    thread.headEntryId(),
                                    StoreTestSupport.branchSettings()),
                                null,
                                null);
                          })));
      assertTrue(firstInputEntered.await(10, TimeUnit.SECONDS));

      Future<SubagentTaskReceipt> second =
          pool.submit(
              () ->
                  runtime.startSubagentTask(
                      subagentStart(
                          secondRequest,
                          parent.rootEntryId(),
                          (thread, epoch) ->
                              new UserMessageCommandPayload(AgentMessage.user("follow-up")))));
      releaseFirstInput.countDown();

      SubagentTaskReceipt r1 = first.get(10, TimeUnit.SECONDS);
      SubagentTaskReceipt r2 = second.get(10, TimeUnit.SECONDS);
      assertFalse(r1.appended());
      assertEquals(firstRequest.invocationId(), r1.jobId());
      assertEquals(childId, r1.threadId());

      assertTrue(r2.appended());
      assertEquals(r1.jobId(), r2.jobId());
      assertEquals(r1.title(), r2.title());
      assertEquals(childId, r2.threadId());

      assertTrue(findJoin(store, secondRequest.invocationId()).isEmpty());
      assertEquals(1, store.<Integer>transaction(tx -> tx.joins().loadByChild(childId).size()));
      assertEquals(1, count("harness_thread where id = ?", childId));
      assertEquals(2, count("harness_thread_command where thread_id = ?", childId));
      assertTrue(
          store.<Boolean>transaction(
              tx ->
                  tx.commands()
                      .findByIdempotencyKey(
                          childId,
                          CommandKeyKind.SUBAGENT_INPUT,
                          CommandKeyKind.SUBAGENT_INPUT.forInvocation(secondRequest.invocationId()))
                      .isPresent()));
    } finally {
      releaseFirstInput.countDown();
      pool.shutdownNow();
    }
  }

  @Test
  void parentStoppedDuringPreparationRejectsAndLeavesNoRows() throws Exception {
    var parent = seedThreadBaseline(store);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            nextFixtureId(),
            parent.threadId(),
            "late task",
            "agent",
            null,
            "Late task",
            "c1",
            nextFixtureId());
    Long childId = request.childThreadId();
    int sessionsBefore = jdbc.queryForObject("select count(*) from harness_session", Integer.class);

    CountDownLatch preparing = new CountDownLatch(1);
    CountDownLatch releaseAfterStop = new CountDownLatch(1);
    Long owner = nextFixtureId();
    Long parentAgentId = nextFixtureId();
    var identity =
        new TurnIdentity(
            nextFixtureId(),
            owner,
            nextFixtureId(),
            new TurnIdentity.AgentRef(parentAgentId, owner, "builtin"),
            null,
            List.of(),
            1L);
    HarnessRuntime kernel = spy(runtime);
    doReturn(Optional.of(new RunningToolCall(parent.threadId(), parent.rootEntryId(), identity)))
        .when(kernel)
        .findRunningToolCall(request.invocationId());
    AgentRuntime parentAgent = mock(AgentRuntime.class);
    when(parentAgent.subagents())
        .thenReturn(List.of(new AgentRuntime.SubagentRuntime(AGENT_ID, "agent", "agent", null)));
    AgentRuntime child = mock(AgentRuntime.class);
    when(child.agentId()).thenReturn(AGENT_ID);
    when(child.ownerId()).thenReturn(owner);
    when(child.driverId()).thenReturn("builtin");
    AgentRuntimeReader agents = mock(AgentRuntimeReader.class);
    when(agents.readCurrentAgent(parentAgentId, owner)).thenReturn(parentAgent);
    when(agents.resolve(AGENT_ID, null)).thenReturn(child);
    var beans = new StaticListableBeanFactory();
    beans.addBean("agents", agents);
    TurnPreparation preparation = mock(TurnPreparation.class);
    var target = new TurnPreparation.Target(parent.sessionId(), childId);
    var selection =
        new TurnPreparation.Selection(
            TurnPreparation.Purpose.MESSAGE,
            owner,
            target,
            identity.spaceId(),
            null,
            child,
            null,
            null);
    when(preparation.select(
            TurnPreparation.Purpose.MESSAGE, owner, target, identity.spaceId(), null, child))
        .thenReturn(selection);
    var prepared = new TurnPreparation.Prepared(selection, null, null, null, null, null);
    when(preparation.prepare(selection))
        .thenAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              preparing.countDown();
              await(releaseAfterStop);
              return prepared;
            });
    when(preparation.freeze(prepared, selection)).thenReturn("{}");
    var admission =
        new SubagentTurnAdmission(
            mock(HarnessTurnAuthorization.class),
            beans.getBeanProvider(AgentRuntimeReader.class),
            preparation,
            new DataSourceTransactionManager(PostgresqlHarnessStoreFixture.dataSource()));
    var runner =
        new SubagentTaskRunner(
            () -> kernel,
            admission,
            preparation,
            () -> new SubagentConfig(5, 5, 5),
            PostgresqlHarnessStoreFixture::nextFixtureId);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<RuntimeException> result =
          pool.submit(
              () -> {
                try {
                  runner.accept(request);
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                }
              });
      assertTrue(preparing.await(10, TimeUnit.SECONDS));
      runtime.stopRoot(parent.threadId());
      assertEquals(
          ThreadExecutionControl.STOPPED,
          runtime.findThreadState(parent.threadId()).orElseThrow().executionControl());
      releaseAfterStop.countDown();

      RuntimeException failure = result.get(10, TimeUnit.SECONDS);
      assertNotNull(failure, "expected subagent task to be rejected after parent stop");
      assertInstanceOf(SubagentTaskRejectedException.class, failure);
      assertEquals("join parent is stopped", failure.getMessage());
      verify(preparation).freeze(prepared, selection);
      assertEquals(
          0, count("durable_work where target_kind = 'THREAD' and target_id = ?", childId));
      assertEquals(0, count("harness_thread where id = ?", childId));
      assertEquals(0, count("harness_thread where parent_thread_id = ?", parent.threadId()));
      assertEquals(0, count("harness_thread_join where invocation_id = ?", request.invocationId()));
      assertEquals(
          sessionsBefore,
          jdbc.queryForObject("select count(*) from harness_session", Integer.class));
    } finally {
      releaseAfterStop.countDown();
      pool.shutdownNow();
    }
  }

  private SubagentTaskStart subagentStart(
      SubagentTaskRequest request,
      Long parentHead,
      BiFunction<ThreadState, Long, UserMessageCommandPayload> input) {
    return new SubagentTaskStart(request, parentHead, AGENT_ID, 5, 5, 5, input);
  }

  private Long seedIdleSubagent(StoreTestSupport.Baseline parent) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(parent.threadId());
          tx.threads().lock(parent.threadId()).orElseThrow();
          Long sessionId = tx.nextId();
          Long rootEntryId = tx.nextId();
          Long threadId = tx.nextId();
          Instant now = tx.now();
          tx.sessions().insert(new Session(sessionId, "idle-child-session", now));
          tx.entries()
              .insert(
                  new Entry(
                      rootEntryId,
                      sessionId,
                      null,
                      new RootPayload(new BranchSettings(AGENT_ID, null)),
                      now));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      parent.threadId(),
                      rootEntryId,
                      null,
                      "idle-child",
                      parent.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      now,
                      now));
          return threadId;
        });
  }

  private int count(String tableAndWhere, Long id) {
    return jdbc.queryForObject("select count(*) from " + tableAndWhere, Integer.class, id);
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for concurrency gate");
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(error);
    }
  }
}
