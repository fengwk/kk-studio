package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 真实 PostgreSQL 上任务创建入口的并发语义，使用闩门控制时序，不使用固定休眠。 */
class PostgresqlTaskCreationConcurrencyTest {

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
              () ->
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
                      }));
      assertTrue(firstInputEntered.await(10, TimeUnit.SECONDS));

      Future<ThreadState> second =
          pool.submit(
              () ->
                  runtime.startPluginTask(
                      taskId,
                      agentId,
                      "Run plugin prompt",
                      thread -> {
                        inputCalls.incrementAndGet();
                        return new UserMessageCommandPayload(AgentMessage.user("plugin prompt"));
                      }));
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
