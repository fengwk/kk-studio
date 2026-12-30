package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtin;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.StoreTestSupport.modelRequest;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.CREATION_REQUEST_HASH;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.findJoin;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.SubagentQuotaExceededException;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelInvocation;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessResult;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Child;
import fun.fengwk.kkstudio.harness.runtime.store.testing.SpawnTestSupport.Ticket;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 真实 PostgreSQL / Testcontainers 事务环境下 Agent spawn 接受（runtime.spawn）与异常回滚 / GC 残留测试。
 *
 * <p>核心验证点：
 *
 * <ul>
 *   <li><b>Preflight 失败全表原子回滚</b>：当 {@code runtime.spawn} 中的 Preflight 抛出异常时，PostgreSQL 的 Session /
 *       Thread / Entry / Command / Join / Work 全表数据原子回滚，零孤儿行残留；
 *   <li><b>配额超限与标识重用回滚</b>：子线程 Join 配额超限或 InvocationId 重用被拒绝时，同样在 PostgreSQL 中不产生任何孤儿记录；
 *   <li><b>并发接受 Tree Lock 串行化</b>：同一父级下的并发子线程接受请求通过 PG Advisory Lock 严格串行化，避免配额竞态；
 *   <li><b>完整生命周期与 GC 验证</b>：子线程从 accept -> model terminal -> Join 冻结 -> 父级交付 NOTIFICATION -> 父级消费，
 *       PostgreSQL 全表状态一致性与最终一致性检验。
 * </ul>
 */
class PostgresqlJoinAcceptanceRollbackTest {

  private static final String HASH = CREATION_REQUEST_HASH;

  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbcTemplate;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, rootSessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
    jdbcTemplate = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
  }

  private static Child newSessionChild(
      Long sessionId, Long childThreadId, Long parentThreadId, String prompt) {
    return newSessionChild(sessionId, childThreadId, parentThreadId, prompt, null);
  }

  private static Child newSessionChild(
      Long sessionId,
      Long childThreadId,
      Long parentThreadId,
      String prompt,
      TurnIdentity identity) {
    return new Child(
        sessionId,
        childThreadId,
        parentThreadId,
        new UserMessageCommandPayload(AgentMessage.user(prompt), identity, null, null));
  }

  private static Ticket joinRequest(
      Long invocationId, Long parentThreadId, Long expectedHead, int concurrentQuota) {
    return Ticket.task(
        invocationId, parentThreadId, expectedHead, HASH, "test-agent", 3, concurrentQuota, 3);
  }

  @Test
  void spawnPreflightFailureRollsBackAllTablesWithoutOrphans() {
    Baseline baseline = seedThreadBaseline(store);
    Long joinInvocationId = nextFixtureId();
    Long childThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(joinInvocationId);
    long sessionsBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_session", Long.class);
    long entriesBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_entry", Long.class);

    assertThrows(
        IllegalStateException.class,
        () ->
            SpawnTestSupport.acceptAndJoin(
                runtime,
                newSessionChild(
                    nextFixtureId(), childThreadId, baseline.threadId(), "run subagent task"),
                joinRequest(joinInvocationId, baseline.threadId(), baseline.rootEntryId(), 3),
                (current, input) -> {
                  throw new IllegalStateException("preflight rejected");
                }));

    assertEquals(
        sessionsBefore,
        jdbcTemplate
            .queryForObject("select count(*) from harness_session", Long.class)
            .longValue());
    assertEquals(
        entriesBefore,
        jdbcTemplate.queryForObject("select count(*) from harness_entry", Long.class).longValue());
    assertNoRow("harness_thread", "id", childThreadId);
    assertNoRow("harness_thread_command", "thread_id", childThreadId);
    assertNoRow("harness_thread_join", "invocation_id", joinInvocationId);
    assertNoRow("durable_work", "target_id", childThreadId);

    ThreadState parentAfter =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(0L, parentAfter.version());
    assertEquals(1L, parentAfter.nextCommandSequence());
    assertEquals(baseline.rootEntryId(), parentAfter.headEntryId());
  }

  @Test
  void spawnQuotaExceededRollsBackEntirely() {
    Baseline baseline = seedThreadBaseline(store);
    Long join1InvocationId = nextFixtureId();
    Ticket join1 = joinRequest(join1InvocationId, baseline.threadId(), baseline.rootEntryId(), 1);
    ThreadState first =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            newSessionChild(nextFixtureId(), nextFixtureId(), baseline.threadId(), "task 1"),
            join1,
            AcceptancePreflight.IDENTITY);
    assertNotNull(first);
    long sessionsBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_session", Long.class);
    long threadsBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_thread", Long.class);

    Long join2InvocationId = nextFixtureId();
    Long child2ThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(join2InvocationId);
    assertThrows(
        SubagentQuotaExceededException.class,
        () ->
            SpawnTestSupport.acceptAndJoin(
                runtime,
                newSessionChild(nextFixtureId(), child2ThreadId, baseline.threadId(), "task 2"),
                joinRequest(join2InvocationId, baseline.threadId(), baseline.rootEntryId(), 1),
                AcceptancePreflight.IDENTITY));

    assertEquals(
        sessionsBefore,
        jdbcTemplate
            .queryForObject("select count(*) from harness_session", Long.class)
            .longValue());
    assertEquals(
        threadsBefore,
        jdbcTemplate.queryForObject("select count(*) from harness_thread", Long.class).longValue());
    assertNoRow("harness_thread", "id", child2ThreadId);
    assertNoRow("harness_thread_join", "invocation_id", join2InvocationId);
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.threads().listChildren(baseline.threadId()).size()));
    assertTrue(findJoin(store, join1InvocationId).isPresent());
  }

  @Test
  void reusedInvocationIdReplaysWithoutOrphans() {
    Baseline baseline = seedThreadBaseline(store);
    Long sharedInvocationId = nextFixtureId();
    Ticket join1 = joinRequest(sharedInvocationId, baseline.threadId(), baseline.rootEntryId(), 3);
    ThreadState first =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            newSessionChild(
                nextFixtureId(), nextFixtureId(), baseline.threadId(), "initial subagent"),
            join1,
            AcceptancePreflight.IDENTITY);
    long sessionsBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_session", Long.class);
    long threadsBefore =
        jdbcTemplate.queryForObject("select count(*) from harness_thread", Long.class);

    ThreadState replayed =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            newSessionChild(
                nextFixtureId(), nextFixtureId(), baseline.threadId(), "conflicting subagent"),
            joinRequest(sharedInvocationId, baseline.threadId(), baseline.rootEntryId(), 3),
            AcceptancePreflight.IDENTITY);

    assertEquals(first, replayed);
    assertEquals(
        sessionsBefore,
        jdbcTemplate
            .queryForObject("select count(*) from harness_session", Long.class)
            .longValue());
    assertEquals(
        threadsBefore,
        jdbcTemplate.queryForObject("select count(*) from harness_thread", Long.class).longValue());
    ThreadJoin initialJoin = findJoin(store, sharedInvocationId).orElseThrow();
    assertEquals(first.id(), initialJoin.childThreadId());
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.threads().listChildren(baseline.threadId()).size()));
  }

  @Test
  void concurrentSpawnOnSameTreeSerializesViaTreeLockOnPostgres() throws Exception {
    // 测试意图：验证同一父执行树下的并发 spawn 能够通过 Tree Advisory Lock 在 PostgreSQL 级别实现安全串行化互斥，
    // 事务 A 持锁期间事务 B 阻塞等待，事务 A 提交后事务 B 顺利完成，最终两子树均正确落库且祖先链与子线程关系完整。
    Baseline baseline = seedThreadBaseline(store);

    Long child1SessionId = nextFixtureId();
    Long join1Id = nextFixtureId();
    Long child1ThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(join1Id);

    Long child2SessionId = nextFixtureId();
    Long join2Id = nextFixtureId();
    Long child2ThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(join2Id);

    CountDownLatch tx1HoldingLock = new CountDownLatch(1);
    CountDownLatch tx1CanCommit = new CountDownLatch(1);
    CountDownLatch tx2Started = new CountDownLatch(1);

    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      // 线程 1：执行 spawn，在 preflight 内通知持锁并等待
      Future<ThreadState> future1 =
          executor.submit(
              () ->
                  SpawnTestSupport.acceptAndJoin(
                      runtime,
                      newSessionChild(
                          child1SessionId, child1ThreadId, baseline.threadId(), "task 1"),
                      joinRequest(join1Id, baseline.threadId(), baseline.rootEntryId(), 5),
                      (current, input) -> {
                        tx1HoldingLock.countDown();
                        try {
                          if (!tx1CanCommit.await(10, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("timeout on tx1CanCommit");
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(e);
                        }
                        return input;
                      }));

      // 等待线程 1 已经拿到树锁并进入 preflight
      assertTrue(tx1HoldingLock.await(10, TimeUnit.SECONDS));

      // 线程 2：尝试在同一个父树下执行 spawn，内部 lockTreeAndAncestors 必须被 PG 阻塞
      Future<ThreadState> future2 =
          executor.submit(
              () -> {
                tx2Started.countDown();
                return SpawnTestSupport.acceptAndJoin(
                    runtime,
                    newSessionChild(child2SessionId, child2ThreadId, baseline.threadId(), "task 2"),
                    joinRequest(join2Id, baseline.threadId(), baseline.rootEntryId(), 5),
                    AcceptancePreflight.IDENTITY);
              });

      assertTrue(tx2Started.await(10, TimeUnit.SECONDS));

      // 验证线程 2 此时处于阻塞状态
      assertThrows(
          TimeoutException.class,
          () -> future2.get(150, TimeUnit.MILLISECONDS),
          "Tx 2 must be blocked by Tx 1's tree advisory lock on PostgreSQL");

      // 允许线程 1 提交
      tx1CanCommit.countDown();
      ThreadState accepted1 = future1.get(10, TimeUnit.SECONDS);
      ThreadState accepted2 = future2.get(10, TimeUnit.SECONDS);

      assertNotNull(accepted1);
      assertNotNull(accepted2);

      // 验证在 PG 中两个子线程与 Join 均成功写入，且祖先链完全正确
      assertEquals(
          List.of(child1ThreadId, baseline.threadId()),
          store.transaction(tx -> tx.threads().findAncestorChain(child1ThreadId)));
      assertEquals(
          List.of(child2ThreadId, baseline.threadId()),
          store.transaction(tx -> tx.threads().findAncestorChain(child2ThreadId)));

      List<ThreadState> children =
          store.transaction(tx -> tx.threads().listChildren(baseline.threadId()));
      assertEquals(2, children.size());
      assertTrue(children.stream().anyMatch(c -> c.id().equals(child1ThreadId)));
      assertTrue(children.stream().anyMatch(c -> c.id().equals(child2ThreadId)));

      assertTrue(findJoin(store, join1Id).isPresent());
      assertTrue(findJoin(store, join2Id).isPresent());
    }
  }

  @Test
  void concurrentIdenticalChildNewSessionReplayBlocksOnTreeLockWithoutDuplicateRows()
      throws Exception {
    // 测试意图：同一父执行树下两个完全相同的 NEW_SESSION(子) 请求并发到达时，第二个必须在 PG 树 advisory lock 上阻塞；
    // 第一个提交后第二个在树锁内复读到已存在的子线程，走 exact replay：Session/Entry/Thread/Command/Join/Work 均只有一行。
    // 子 Session/Thread 的 Long 故意小于父，验证复读后的补锁仍按 Long 升序完成，不存在“父已锁、回补低 Long 子”的逆序。
    Long childSessionId = TestIds.id(5000);
    UUID childCommandKey = TestIds.key(5002);
    Long joinInvocationId = TestIds.id(5003);
    Long childThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(joinInvocationId);
    Long parentSessionId = TestIds.id(5004);
    Long parentRootEntryId = TestIds.id(5005);
    Long parentThreadId = TestIds.id(5006);

    store.transaction(
        tx -> {
          tx.sessions().insert(StoreTestSupport.session(parentSessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(parentRootEntryId, parentSessionId));
          tx.threads()
              .insert(
                  new ThreadState(
                      parentThreadId,
                      parentSessionId,
                      null,
                      parentRootEntryId,
                      HASH,
                      "parent",
                      parentThreadId,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });

    Child request =
        newSession(childSessionId, childThreadId, parentThreadId, childCommandKey, "child task");
    Ticket join = joinRequest(joinInvocationId, parentThreadId, parentRootEntryId, 3);

    CountDownLatch tx1HoldingTreeLock = new CountDownLatch(1);
    CountDownLatch tx1CanCommit = new CountDownLatch(1);
    CountDownLatch tx2Started = new CountDownLatch(1);

    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<ThreadState> first =
          executor.submit(
              () ->
                  SpawnTestSupport.acceptAndJoin(
                      runtime,
                      request,
                      join,
                      (current, input) -> {
                        tx1HoldingTreeLock.countDown();
                        awaitOrFail(tx1CanCommit);
                        return input;
                      }));
      assertTrue(tx1HoldingTreeLock.await(10, TimeUnit.SECONDS));

      Future<ThreadState> second =
          executor.submit(
              () -> {
                tx2Started.countDown();
                return SpawnTestSupport.acceptAndJoin(
                    runtime, request, join, AcceptancePreflight.IDENTITY);
              });
      assertTrue(tx2Started.await(10, TimeUnit.SECONDS));
      assertThrows(
          TimeoutException.class,
          () -> second.get(250, TimeUnit.MILLISECONDS),
          "identical replay must block on the parent tree advisory lock");

      tx1CanCommit.countDown();
      ThreadState acceptedFirst = first.get(10, TimeUnit.SECONDS);
      ThreadState acceptedSecond = second.get(10, TimeUnit.SECONDS);

      assertEquals(acceptedFirst, acceptedSecond);
      assertEquals(childThreadId, acceptedSecond.id());
      assertEquals(2L, acceptedSecond.nextCommandSequence());
    }

    Long actualSessionId = runtime.findThreadState(childThreadId).orElseThrow().sessionId();
    assertSingleRow("harness_session", "id", actualSessionId);
    assertSingleRow("harness_entry", "session_id", actualSessionId);
    assertSingleRow("harness_thread", "id", childThreadId);
    assertSingleRow("harness_thread_command", "thread_id", childThreadId);
    assertSingleRow("harness_thread_join", "invocation_id", joinInvocationId);
    assertSingleRow("durable_work", "target_id", childThreadId);
    assertEquals(
        List.of(childThreadId, parentThreadId),
        store.transaction(tx -> tx.threads().findAncestorChain(childThreadId)));
  }

  private static Child newSession(
      Long sessionId, Long threadId, Long parentThreadId, UUID commandKey, String prompt) {
    return new Child(
        sessionId,
        threadId,
        parentThreadId,
        new UserMessageCommandPayload(AgentMessage.user(prompt)));
  }

  private static void awaitOrFail(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("timed out waiting for the coordinating latch");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void assertSingleRow(String table, String column, Long id) {
    assertEquals(
        1,
        jdbcTemplate.queryForObject(
            "select count(*) from " + table + " where " + column + " = ?", Integer.class, id),
        table + " must contain exactly one row for " + column + " = " + id);
  }

  @Test
  void garbageCollectionAndFullLifecyclePostgresVerification() throws Exception {
    // 测试意图：真实 PostgreSQL 端到端完整生命周期与 GC 清理验证：
    // 1. spawn 接受子任务及 join 凭据；
    // 2. 模拟并发中途失败的垃圾请求并验证无脏数据残留；
    // 3. 由具体生产 ThreadProcessor 消费并推进子线程直至 IDLE；
    // 4. 直接查询 PG 数据表校验 harness_thread_join 各回执字段的真实落库（matched, idle_version, result_head,
    // delivery_seq）；
    // 5. 验证父线程接收到系统 NOTIFICATION 交付命令，并由 ThreadProcessor 驱动父级顺利开启下一轮 Turn。
    Instant now = T1;
    PostgresqlThreadProcessorTestSupport.AdmittedRoot baseline =
        PostgresqlThreadProcessorTestSupport.seedAdmittedRoot(store, runtime, "parent task");
    PostgresqlThreadProcessorTestSupport.closeAdmittedRoot(store, baseline);
    Long parentHeadEntryId =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId());

    Long childSessionId = nextFixtureId();
    Long joinInvocationId = nextFixtureId();
    Long childThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(joinInvocationId);

    // 1. 正常接受子任务
    ThreadState accepted =
        SpawnTestSupport.acceptAndJoin(
            runtime,
            newSessionChild(
                childSessionId, childThreadId, baseline.threadId(), "calculate factorial(5)"),
            joinRequest(joinInvocationId, baseline.threadId(), parentHeadEntryId, 3),
            AcceptancePreflight.IDENTITY);
    assertNotNull(accepted);

    // 2. 插入并回滚一个失败的垃圾请求，验证 PG 表级隔离
    Long abortedSessionId = nextFixtureId();
    Long abortedJoinId = nextFixtureId();
    Long abortedThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(abortedJoinId);
    assertThrows(
        RuntimeException.class,
        () ->
            SpawnTestSupport.acceptAndJoin(
                runtime,
                newSessionChild(abortedSessionId, abortedThreadId, baseline.threadId(), "garbage"),
                joinRequest(abortedJoinId, baseline.threadId(), parentHeadEntryId, 3),
                (current, input) -> {
                  throw new RuntimeException("abort");
                }));
    assertEquals(
        0,
        jdbcTemplate.queryForObject(
            "select count(*) from harness_thread where id = ?", Integer.class, abortedThreadId));
    assertEquals(
        0,
        jdbcTemplate.queryForObject(
            "select count(*) from harness_thread_join where invocation_id = ?",
            Integer.class,
            abortedJoinId));

    // 3. 驱动子线程执行：第一步消费 INPUT 启动 Turn 并生成 ModelInvocation
    ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    try {
      TurnResolver resolver =
          (threadId, rootSessionId, path, preparationJson) ->
              new TurnResolver.Resolved(
                  PostgresqlThreadProcessorTestSupport.consistentRequest(path, modelRequest()));
      ThreadProcessor processor =
          new ThreadProcessor(
              store,
              builtinRegistry(store, resolver),
              new ThreadProcessorConfig(
                  () -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));

      ClaimedWork childWork1 =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(30),
                              null))
              .orElseThrow();
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(childWork1));

      // 模拟外部模型执行完成并回写 SUCCEEDED 结果
      Long modelId =
          store.transaction(
              tx -> {
                tx.threads().lock(childThreadId).orElseThrow();
                var path =
                    tx.entries()
                        .loadPath(tx.threads().find(childThreadId).orElseThrow().headEntryId());
                Long turnStartId = path.openTurnStart().orElseThrow().id();
                ModelInvocation found =
                    builtin(store, tx)
                        .findModelInvocationByTurn(childThreadId, turnStartId)
                        .orElseThrow();
                ModelInvocation model =
                    builtin(store, tx).lockModelInvocation(found.id()).orElseThrow();
                builtin(store, tx).updateModelInvocation(model.markRunning(T2));
                model = builtin(store, tx).lockModelInvocation(found.id()).orElseThrow();
                builtin(store, tx)
                    .updateModelInvocation(
                        model.succeed(
                            StoreTestSupport.assistantResponse(), model.streamCheckpoint(), T2));
                tx.work().request(new WorkTarget(WorkTargetType.THREAD, childThreadId));
                return found.id();
              });

      // 驱动子线程执行：第二步 Terminal Model Apply，闭合 Turn，子线程进入 IDLE 并触发 Join 匹配和父级交付
      ClaimedWork childWork2 =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(30),
                              null))
              .orElseThrow();
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(childWork2));

      // 4. 直接从 PG 数据库底层查询 harness_thread_join 表，确认各字段真实正确落库
      ThreadJoin joinInPg = findJoin(store, joinInvocationId).orElseThrow();
      assertTrue(joinInPg.matched(), "Join must be matched in PostgreSQL");
      assertNotNull(joinInPg.terminalEntryId(), "Join must freeze a terminal entry");
      // 子线程执行终止后持久执行控制保持 RUNNABLE（Join 配额按未完成 Join 计数，不依赖递归 IDLE）
      ThreadState finalChildState =
          store.transaction(tx -> tx.threads().find(childThreadId).orElseThrow());
      assertEquals(ThreadExecutionControl.RUNNABLE, finalChildState.executionControl());
      assertEquals(2L, joinInPg.deliveryCommandSequence());

      // 5. 校验父线程收到唯一的 NOTIFICATION 交付命令
      List<ThreadCommand> parentQueued =
          store.transaction(
              tx -> {
                tx.threads().lock(baseline.threadId());
                return tx.commands().loadQueued(baseline.threadId());
              });
      assertEquals(1, parentQueued.size());
      ThreadCommand deliveredCmd = parentQueued.get(0);
      assertEquals(ThreadCommandType.NOTIFICATION, deliveredCmd.type());
      assertEquals(CommandKeyKind.JOB_RESULT, deliveredCmd.keyKind());
      assertEquals(
          CommandKeyKind.JOB_RESULT.forInvocation(joinInvocationId), deliveredCmd.idempotencyKey());
      assertEquals(2L, deliveredCmd.sequence(), "sequence 1 is the admitted parent input");

      Long oldHead =
          store.transaction(
              tx -> tx.threads().find(baseline.threadId()).orElseThrow().headEntryId());
      // 6. 驱动父线程消费该交付回执，启动父级 Turn
      ClaimedWork parentWork =
          store
              .transaction(
                  tx ->
                      tx.work()
                          .claimNext(
                              WorkTargetType.THREAD,
                              UUID.randomUUID(),
                              Duration.ofSeconds(30),
                              null))
              .orElseThrow();
      assertEquals(ThreadProcessResult.COMPLETED, processor.process(parentWork));

      // 父级 Turn 已开启，交付命令已成功从队列消费并绑定到新 Entry
      ThreadState parentAfterTurn =
          store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
      var parentPath =
          store.transaction(tx -> tx.entries().loadPath(parentAfterTurn.headEntryId()));
      ThreadCommand applied =
          store.transaction(
              tx ->
                  tx.commands()
                      .find(baseline.threadId(), joinInPg.deliveryCommandSequence())
                      .orElseThrow());
      assertEquals(ThreadCommandState.APPLIED, applied.state());
      var added =
          parentPath.entries().stream()
              .dropWhile(entry -> !entry.id().equals(oldHead))
              .skip(1)
              .dropWhile(entry -> !(entry.payload() instanceof TurnStartPayload))
              .toList();
      var start = assertInstanceOf(TurnStartPayload.class, added.getFirst().payload());
      assertEquals(TurnStartReason.INPUT, start.reason());
      assertEquals(baseline.threadId(), start.ownerThreadId());
      var notification = added.get(1);
      assertEquals(applied.appliedEntryId(), notification.id());
      assertEquals(
          assertInstanceOf(NotificationCommandPayload.class, deliveredCmd.payload()).notification(),
          notification.payload());
    } finally {
      scheduler.shutdownNow();
    }
  }

  @Test
  void globalJoinAdmissionSerializesConcurrentNewSessionsAcrossRootTreesAndEnforcesCap()
      throws Exception {
    // 测试意图：task 的全局并发上限在真实 PG 上跨 root 生效——两个不同执行树的子 Session 创建并发到达时，
    // 第二个必须在全局 Join 准入锁上阻塞（两棵树互不相干，Tree advisory lock 不会相遇）；第一个提交后
    // 全局活跃子线程已达上限，第二个在准入锁内被确定性拒绝且不留下任何 Session/Entry/Thread/Command/Join/Work 孤儿；
    // 额度释放后同一请求可成功创建，exact replay 不重复占额度。
    Long rootASessionId = TestIds.id(7000);
    Long rootARootEntryId = TestIds.id(7001);
    Long rootAThreadId = TestIds.id(7002);
    Long childASessionId = TestIds.id(7003);
    UUID childACommandKey = TestIds.key(7005);
    Long joinAInvocationId = TestIds.id(7006);
    Long childAThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(joinAInvocationId);
    Long rootBSessionId = TestIds.id(7010);
    Long rootBRootEntryId = TestIds.id(7011);
    Long rootBThreadId = TestIds.id(7012);
    Long childBSessionId = TestIds.id(7013);
    UUID childBCommandKey = TestIds.key(7015);
    Long joinBInvocationId = TestIds.id(7016);
    Long childBThreadId = PostgresqlHarnessStoreFixture.spawnedThreadId(joinBInvocationId);

    seedRootThread(rootASessionId, rootARootEntryId, rootAThreadId);
    seedRootThread(rootBSessionId, rootBRootEntryId, rootBThreadId);

    Child requestA =
        newSession(childASessionId, childAThreadId, rootAThreadId, childACommandKey, "child A");
    Ticket joinA = globalJoinRequest(joinAInvocationId, rootAThreadId, rootARootEntryId, 1);
    Child requestB =
        newSession(childBSessionId, childBThreadId, rootBThreadId, childBCommandKey, "child B");
    Ticket joinB = globalJoinRequest(joinBInvocationId, rootBThreadId, rootBRootEntryId, 1);

    int sessionsBeforeAdmit =
        jdbcTemplate.queryForObject("select count(*) from harness_session", Integer.class);
    CountDownLatch tx1HoldingAdmission = new CountDownLatch(1);
    CountDownLatch tx1CanCommit = new CountDownLatch(1);
    CountDownLatch tx2Started = new CountDownLatch(1);

    try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
      Future<ThreadState> first =
          executor.submit(
              () ->
                  SpawnTestSupport.acceptAndJoin(
                      runtime,
                      requestA,
                      joinA,
                      (current, input) -> {
                        tx1HoldingAdmission.countDown();
                        awaitOrFail(tx1CanCommit);
                        return input;
                      }));
      assertTrue(tx1HoldingAdmission.await(10, TimeUnit.SECONDS));

      Future<ThreadState> second =
          executor.submit(
              () -> {
                tx2Started.countDown();
                return SpawnTestSupport.acceptAndJoin(
                    runtime, requestB, joinB, AcceptancePreflight.IDENTITY);
              });
      assertTrue(tx2Started.await(10, TimeUnit.SECONDS));
      assertThrows(
          TimeoutException.class,
          () -> second.get(250, TimeUnit.MILLISECONDS),
          "concurrent child admission on another root must block on the global join admission lock");

      tx1CanCommit.countDown();
      assertEquals(childAThreadId, first.get(10, TimeUnit.SECONDS).id());
      ExecutionException rejected =
          assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
      assertInstanceOf(SubagentQuotaExceededException.class, rejected.getCause());
    }

    // 额度被 A 树的 childA1 占满，被拒绝的 B 请求零残留
    assertEquals(1, incompleteSubagentJoins());
    assertEquals(
        sessionsBeforeAdmit + 1,
        jdbcTemplate.queryForObject("select count(*) from harness_session", Integer.class));
    assertEquals(
        0, store.<Integer>transaction(tx -> tx.threads().listChildren(rootBThreadId).size()));
    assertNoRow("harness_thread", "id", childBThreadId);
    assertNoRow("harness_thread_command", "thread_id", childBThreadId);
    assertNoRow("harness_thread_join", "invocation_id", joinBInvocationId);
    assertNoRow("durable_work", "target_id", childBThreadId);

    // 经真实 Stop 路径原子冻结结果并交付父通知，释放未完成 Join 的额度。
    ThreadState child = store.transaction(tx -> tx.threads().find(childAThreadId).orElseThrow());
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime, new StopCommand(childAThreadId, UUID.randomUUID(), child.version())));
    ThreadJoin settled = findJoin(store, joinAInvocationId).orElseThrow();
    assertTrue(settled.matched());
    assertNotNull(settled.deliveryCommandSequence());
    assertEquals(0, incompleteSubagentJoins());

    // 同一请求在额度释放后成功创建
    ThreadState retried =
        SpawnTestSupport.acceptAndJoin(runtime, requestB, joinB, AcceptancePreflight.IDENTITY);
    assertEquals(2L, retried.nextCommandSequence());
    assertSingleRow("harness_session", "id", retried.sessionId());
    assertSingleRow("harness_thread", "id", childBThreadId);
    assertSingleRow("harness_thread_command", "thread_id", childBThreadId);
    assertSingleRow("harness_thread_join", "invocation_id", joinBInvocationId);
    assertEquals(1, incompleteSubagentJoins());

    // exact replay 命中既有 Join，不重复占额度
    ThreadState replayed =
        SpawnTestSupport.acceptAndJoin(runtime, requestB, joinB, AcceptancePreflight.IDENTITY);
    assertEquals(retried, replayed);
    assertEquals(1, incompleteSubagentJoins());
  }

  /** 种入一个无父 root Thread（只含 ROOT Entry），用于构造互不相干的执行树。 */
  private void seedRootThread(Long sessionId, Long rootEntryId, Long threadId) {
    store.transaction(
        tx -> {
          tx.sessions().insert(StoreTestSupport.session(sessionId));
          tx.entries().insert(StoreTestSupport.rootEntry(rootEntryId, sessionId));
          tx.threads()
              .insert(
                  new ThreadState(
                      threadId,
                      sessionId,
                      null,
                      rootEntryId,
                      HASH,
                      "root",
                      threadId,
                      null,
                      ThreadKind.USER,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
  }

  private static Ticket globalJoinRequest(
      Long invocationId, Long parentThreadId, Long expectedHead, int globalCap) {
    return Ticket.task(
        invocationId, parentThreadId, expectedHead, HASH, "test-agent", 3, 5, globalCap);
  }

  private int incompleteSubagentJoins() {
    return store.transaction(tx -> tx.joins().countIncompleteSubagent());
  }

  private void assertNoRow(String table, String column, Long id) {
    assertEquals(
        0,
        jdbcTemplate.queryForObject(
            "select count(*) from " + table + " where " + column + " = ?", Integer.class, id),
        table + " must not contain any row for " + column + " = " + id);
  }
}
