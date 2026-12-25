package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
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

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** 真实 PostgreSQL 上任务创建入口的并发语义，使用闩门控制时序，不使用固定休眠。 */
class PostgresqlTaskCreationConcurrencyTest {

  private static final UUID AGENT_ID = UUID.randomUUID();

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
            builtinRegistry(store, (threadId, sessionId, path, prep, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  @Test
  void concurrentSameInvocationSubagentCreatesOneThreadCommandAndJoin() throws Exception {
    var parent = seedThreadBaseline(store);
    SubagentTaskRequest request =
        new SubagentTaskRequest(
            UUID.randomUUID(),
            parent.threadId(),
            "subagent prompt",
            "agent",
            null,
            null,
            "Task title",
            "call-1");
    UUID expectedChild = request.childThreadId();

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
                          thread -> {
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
                          thread -> {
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
    UUID childId = seedIdleSubagent(parent);
    SubagentTaskRequest firstRequest =
        new SubagentTaskRequest(
            UUID.randomUUID(),
            parent.threadId(),
            "first task",
            null,
            null,
            childId,
            "First title",
            "c1");
    SubagentTaskRequest secondRequest =
        new SubagentTaskRequest(
            UUID.randomUUID(), parent.threadId(), "follow-up", null, null, childId, null, "c2");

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
                          thread -> {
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
                          thread ->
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

      assertTrue(runtime.findJoin(secondRequest.invocationId()).isEmpty());
      assertEquals(1, store.<Integer>transaction(tx -> tx.joins().loadByChild(childId).size()));
      assertEquals(1, count("harness_thread where id = ?", childId));
      assertEquals(2, count("harness_thread_command where thread_id = ?", childId));
      assertTrue(
          store.<Boolean>transaction(
              tx ->
                  tx.commands()
                      .findByIdempotencyKey(childId, secondRequest.invocationId())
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
            UUID.randomUUID(),
            parent.threadId(),
            "late task",
            "agent",
            null,
            null,
            "Late task",
            "c1");
    UUID childId = request.childThreadId();
    int sessionsBefore = jdbc.queryForObject("select count(*) from harness_session", Integer.class);

    CountDownLatch preparing = new CountDownLatch(1);
    CountDownLatch releaseAfterStop = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<RuntimeException> result =
          pool.submit(
              () -> {
                preparing.countDown();
                await(releaseAfterStop);
                try {
                  runtime.startSubagentTask(
                      subagentStart(
                          request,
                          parent.rootEntryId(),
                          thread -> new UserMessageCommandPayload(AgentMessage.user("late task"))));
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

  @Test
  void concurrentPluginTaskSubmissionsCreateOneExecutionRoot() throws Exception {
    UUID taskId = UUID.randomUUID();
    UUID agentId = UUID.randomUUID();
    CountDownLatch firstInputEntered = new CountDownLatch(1);
    CountDownLatch releaseFirstInput = new CountDownLatch(1);
    AtomicInteger inputCalls = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(2);

    try {
      Future<ThreadState> first =
          pool.submit(
              () -> {
                runtime.startPluginTask(
                    taskId,
                    agentId,
                    "Run plugin prompt",
                    thread -> {
                      if (inputCalls.incrementAndGet() == 1) {
                        firstInputEntered.countDown();
                        await(releaseFirstInput);
                      }
                      return new UserMessageCommandPayload(AgentMessage.user("plugin prompt"));
                    });
                return runtime.findThreadState(taskId).orElseThrow();
              });
      assertTrue(firstInputEntered.await(10, TimeUnit.SECONDS));

      Future<ThreadState> second =
          pool.submit(
              () -> {
                runtime.startPluginTask(
                    taskId,
                    agentId,
                    "Run plugin prompt",
                    thread -> {
                      inputCalls.incrementAndGet();
                      return new UserMessageCommandPayload(AgentMessage.user("plugin prompt"));
                    });
                return runtime.findThreadState(taskId).orElseThrow();
              });
      releaseFirstInput.countDown();

      ThreadState left = first.get(10, TimeUnit.SECONDS);
      ThreadState right = second.get(10, TimeUnit.SECONDS);
      assertEquals(taskId, left.id());
      assertEquals(left.id(), right.id());
      assertEquals(1, inputCalls.get());
      assertEquals(1, count("harness_thread where id = ?", taskId));
      assertEquals(1, count("harness_session where id = ?", taskId));
      assertEquals(1, count("harness_thread_command where thread_id = ?", taskId));
      assertEquals(1, count("harness_thread_join where invocation_id = ?", taskId));
      assertEquals(2L, left.nextCommandSequence());
    } finally {
      releaseFirstInput.countDown();
      pool.shutdownNow();
    }
  }

  private SubagentTaskStart subagentStart(
      SubagentTaskRequest request,
      UUID parentHead,
      Function<ThreadState, UserMessageCommandPayload> input) {
    return new SubagentTaskStart(request, parentHead, AGENT_ID, request.maxTurns(), 5, 5, 5, input);
  }

  private UUID seedIdleSubagent(StoreTestSupport.Baseline parent) {
    return store.transaction(
        tx -> {
          tx.threads().lockTree(parent.threadId());
          tx.threads().lock(parent.threadId()).orElseThrow();
          UUID sessionId = tx.nextId();
          UUID rootEntryId = tx.nextId();
          UUID threadId = tx.nextId();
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

  private int count(String tableAndWhere, UUID id) {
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
