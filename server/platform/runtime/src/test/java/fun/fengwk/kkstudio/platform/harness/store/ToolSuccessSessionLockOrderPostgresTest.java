package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolCall;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.resource.ResourceRef;
import fun.fengwk.kkstudio.common.result.ResourceResultContent;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryPolicy;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.spi.ToolInvocationRequest;
import fun.fengwk.kkstudio.harness.spi.ToolSuccess;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ProcessResult;
import fun.fengwk.kkstudio.harness.spi.work.ProcessorLeaseConfig;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.tool.gateway.GlobalStorageToolResultHistoryMaterializer;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.storage.InMemoryS3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import javax.sql.DataSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 工具成功提交与独占锁定同一 Session 的操作并发时，双方都按 Session → Thread 加锁。 */
class ToolSuccessSessionLockOrderPostgresTest extends PostgresSpringTestSupport {

  private static final long WAIT_SECONDS = 60;
  private static final Duration LEASE = Duration.ofMinutes(5);
  private static final UUID OLD_LEASE = UUID.randomUUID();
  private static final EnvironmentId ENVIRONMENT = new EnvironmentId(TestIds.id(1));

  @Autowired private GlobalStorageToolResultHistoryMaterializer materializer;
  @Autowired private StorageUploadService uploads;
  @Autowired private StorageFileGrants grants;
  @Autowired private InMemoryS3StorageService s3Storage;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;

  private final Long actor = nextFixtureId();
  private HarnessStore store;
  private HarnessRuntime runtime;
  private ScheduledExecutorService scheduler;

  @BeforeEach
  void setUp() {
    s3Storage.clear();
    store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            transactionManager,
            PostgresqlHarnessStoreFixture::nextFixtureId,
            new PostgresNotificationBus(
                new JdbcTemplate(dataSource),
                Set.of(),
                () -> Duration.ofSeconds(1),
                () -> Duration.ofSeconds(1)));
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
    scheduler = Executors.newSingleThreadScheduledExecutor();
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
        actor);
    for (var fixed :
        List.of(
            TurnControlCommands.ACCOUNT_ACTOR,
            TurnControlCommands.ACCOUNT_AGENT_OWNER,
            TurnControlCommands.ACCOUNT_ENV_OWNER)) {
      jdbc.update(
          "insert into user_account (id, username, password_hash, role) values (?, ?, 'x', 'USER') on conflict (id) do nothing",
          fixed,
          fixed.toString());
    }
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, 'env-owner-one', 'x', 'USER') on conflict (id) do nothing",
        ENVIRONMENT.value());
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, 'env', '{}'::jsonb)",
        ENVIRONMENT.value(),
        actor);
  }

  @AfterEach
  void tearDown() {
    scheduler.shutdownNow();
  }

  /** 删除会话与工具成功提交并发时不得死锁：工具先完成，删除随后按未收敛拒绝。 */
  @Test
  @Timeout(value = 180, unit = TimeUnit.SECONDS)
  void toolSuccessAndSessionDeletionDoNotDeadlock() throws Exception {
    RunningTool tool = seedRunningTool();

    ExecutionException rejected =
        commitWhile(
            tool,
            () -> {
              runtime.deleteBranch(tool.sessionId(), tool.threadId(), ids -> {}, ids -> {});
              return null;
            },
            deletion -> {
              try {
                deletion.get(WAIT_SECONDS, TimeUnit.SECONDS);
                throw new AssertionError("deletion must be rejected while the turn is open");
              } catch (ExecutionException failure) {
                return failure;
              }
            });

    if (!(rejected.getCause() instanceof DomainException domain)) {
      throw new AssertionError("concurrent session deletion failed", rejected.getCause());
    }
    assertEquals("EXECUTION_NOT_SETTLED", domain.reason());
    assertStableSuccess(tool);
  }

  /** 从历史回合创建分支与工具成功提交并发时不得死锁，两者都成功。 */
  @Test
  @Timeout(value = 180, unit = TimeUnit.SECONDS)
  void toolSuccessAndHistoricalBranchDoNotDeadlock() throws Exception {
    RunningTool tool = seedRunningTool();
    Long branchId = nextFixtureId();

    TurnReceipt receipt =
        commitWhile(
            tool,
            () ->
                runtime.createExecutionBranch(
                    tool.threadId(),
                    null,
                    tool.historicalEndId(),
                    branchId,
                    "historical",
                    opening(),
                    AcceptancePreflight.IDENTITY),
            branch -> {
              try {
                return branch.get(WAIT_SECONDS, TimeUnit.SECONDS);
              } catch (ExecutionException failure) {
                throw new AssertionError("concurrent branch creation failed", failure.getCause());
              }
            });

    assertEquals(branchId, receipt.threadId());
    assertEquals(
        tool.historicalEndId(),
        store.transaction(tx -> tx.threads().find(branchId).orElseThrow().headEntryId()));
    assertStableSuccess(tool);
  }

  /** 用 Tool 行锁把成功事务停在已持有 Thread 之后；待竞争事务确实等待该事务时再放行。 */
  private <T, R> R commitWhile(RunningTool tool, Callable<T> competitor, Outcome<T, R> outcome)
      throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);
    ToolProcessor processor = processor(new ReattachGateway(tool, entered, finish));
    var claim =
        store
            .transaction(
                tx -> tx.work().claimNext(WorkTargetType.TOOL, UUID.randomUUID(), LEASE, null))
            .orElseThrow();
    assertEquals(ProcessResult.STARTED, processor.process(claim));
    assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS));

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Connection blocker = dataSource.getConnection()) {
      blocker.setAutoCommit(false);
      try {
        int blockerPid = lockToolRow(blocker, tool.toolId());
        finish.countDown();
        int toolPid = awaitBlockedBy(blockerPid);
        Future<T> competing = executor.submit(competitor);
        awaitBlockedBy(toolPid);
        blocker.rollback();
        return outcome.read(competing);
      } finally {
        finish.countDown();
        blocker.rollback();
        await(() -> !processor.hasActiveExecution());
      }
    }
  }

  private void assertStableSuccess(RunningTool tool) {
    ToolInvocation stored = store.transaction(tx -> tx.tools().find(tool.toolId())).orElseThrow();
    assertEquals(ToolInvocationStatus.SUCCEEDED, stored.status());
    ResourceResultContent content =
        assertInstanceOf(ResourceResultContent.class, stored.result().contents().getFirst());
    assertEquals(
        tool.upload().blobId(), grants.resolve(content.resource().fileToken()).orElseThrow());
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from session_blob_ref where session_id = ? and blob_id = ?",
            Integer.class,
            tool.sessionId(),
            tool.upload().blobId()));
  }

  private RunningTool seedRunningTool() {
    byte[] bytes = "tool output".getBytes(StandardCharsets.UTF_8);
    StorageUploadService.StagedUpload upload =
        uploads.stage("result.txt", "text/plain", new ByteArrayInputStream(bytes), bytes.length);
    var root = seedThreadBaseline(store);
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(root.threadId()).orElseThrow();
          Instant now = tx.now();
          Long closedStart =
              append(
                  tx,
                  root.sessionId(),
                  root.rootEntryId(),
                  resolvedTurnStartPayload(thread.id()),
                  now);
          Long closedUser = append(tx, root.sessionId(), closedStart, userMessagePayload(), now);
          Long closedAnswer = append(tx, root.sessionId(), closedUser, assistantPayload(), now);
          Long closedEnd =
              append(
                  tx,
                  root.sessionId(),
                  closedAnswer,
                  new TurnEndPayload(closedStart, TurnEndOutcome.COMPLETED, false, null),
                  now);
          Long start =
              append(tx, root.sessionId(), closedEnd, resolvedTurnStartPayload(thread.id()), now);
          Long user = append(tx, root.sessionId(), start, userMessagePayload(), now);
          Long assistant = append(tx, root.sessionId(), user, assistantPayload("call-0"), now);
          tx.threads().update(thread.advanceHead(assistant, now));

          Long toolId = tx.nextId();
          tx.tools()
              .insert(
                  List.of(
                      new ToolInvocation(
                          toolId,
                          thread.id(),
                          start,
                          assistant,
                          0,
                          toolCall("call-0"),
                          remoteBinding(),
                          ToolInvocationStatus.READY,
                          0,
                          null,
                          null,
                          null,
                          now,
                          now,
                          null)));
          ToolInvocation ready = tx.tools().lock(toolId).orElseThrow().markApprovalNotRequired(now);
          tx.tools().update(List.of(ready));
          tx.tools().update(List.of(ready.markRunning(now)));
          Long execution =
              ExecutionExitLedger.register(
                      tx,
                      tx.nextId(),
                      thread.id(),
                      toolId,
                      1,
                      OLD_LEASE,
                      ExecutionExitKind.TOOL,
                      null,
                      null,
                      start)
                  .executionId();
          Long remote =
              ExecutionExitLedger.registerCapability(
                      tx,
                      tx.nextId(),
                      thread.id(),
                      toolId,
                      1,
                      OLD_LEASE,
                      execution,
                      ENVIRONMENT,
                      "fs.read")
                  .executionId();
          tx.work().request(new WorkTarget(WorkTargetType.TOOL, toolId));
          return new RunningTool(root.sessionId(), thread.id(), closedEnd, toolId, remote, upload);
        });
  }

  private static Long append(
      HarnessStore.Transaction tx, Long session, Long parent, EntryPayload payload, Instant now) {
    Long id = tx.nextId();
    tx.entries().insert(new Entry(id, session, parent, payload, now));
    return id;
  }

  private static ToolBinding remoteBinding() {
    return new ToolBinding(
        new AgentToolDefinition(
            new ToolDescriptor(
                "bash",
                "bash tool",
                "bash",
                new InputSchema("arguments", Map.of(), Set.of(), true),
                ToolSideEffect.READ_ONLY,
                Duration.ofSeconds(30)),
            ToolVisibility.SELECTABLE),
        EnvironmentSupport.REQUIRED,
        ENVIRONMENT,
        "bash",
        "/workspace");
  }

  private OpeningTurn opening() {
    return new OpeningTurn(
        actor,
        UUID.randomUUID(),
        null,
        AgentMessage.user("branch"),
        new TurnIdentity.AgentRef(TestIds.id(40001), actor, "builtin"),
        new TurnIdentity.Placement(TestIds.id(40002), ENVIRONMENT.value(), "/test"),
        TestIds.id(999));
  }

  private ToolProcessor processor(ToolGateway gateway) {
    InvocationRetryPolicy policy =
        new InvocationRetryPolicy(
            0, InvocationRetryBackoffStrategy.FIXED, Duration.ofSeconds(1), Duration.ofSeconds(1));
    return new ToolProcessor(
        store,
        gateway,
        event -> {},
        new ToolProcessorConfig(
            () -> new ProcessorLeaseConfig(LEASE, Duration.ofMinutes(2)),
            () -> policy,
            () -> Duration.ofSeconds(7),
            () -> Duration.ofSeconds(9),
            Duration.ofMinutes(10)),
        Clock.systemUTC(),
        scheduler,
        Runnable::run,
        ExecutionExitTestSupport.lifecycle(store, Clock.systemUTC()),
        ExecutionExitTestSupport.confirmer(store, Clock.systemUTC()),
        materializer,
        new DriverRegistry(List.of()),
        (identity, request) -> Optional.empty());
  }

  private static int lockToolRow(Connection connection, Long toolId) throws Exception {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "select pg_backend_pid() from harness_tool_invocation where id = ? for update")) {
      statement.setObject(1, toolId);
      try (ResultSet result = statement.executeQuery()) {
        assertTrue(result.next());
        return result.getInt(1);
      }
    }
  }

  private int awaitBlockedBy(int blockerPid) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      List<Integer> pids =
          jdbc.queryForList(
              """
              select pid from pg_stat_activity
              where datname = current_database()
                and wait_event_type = 'Lock'
                and ? = any(pg_blocking_pids(pid))
              """,
              Integer.class,
              blockerPid);
      if (!pids.isEmpty()) {
        return pids.getFirst();
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("no transaction blocked by backend " + blockerPid);
  }

  private static void await(Callable<Boolean> condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (!condition.call()) {
      assertTrue(System.nanoTime() < deadline, "tool execution did not finish");
      Thread.onSpinWait();
    }
  }

  private interface Outcome<T, R> {
    R read(Future<T> future) throws Exception;
  }

  private record RunningTool(
      Long sessionId,
      Long threadId,
      Long historicalEndId,
      Long toolId,
      Long remoteExecutionId,
      StorageUploadService.StagedUpload upload) {}

  private record ReattachGateway(RunningTool tool, CountDownLatch entered, CountDownLatch finish)
      implements ToolGateway {

    @Override
    public PreflightResult preflight(ToolInvocationRequest request, ExecutionScope scope) {
      throw new AssertionError("running tool must be reattached");
    }

    @Override
    public Admission admit(Execution execution) {
      throw new AssertionError("running tool must be reattached");
    }

    @Override
    public Run reattach(ReattachExecution execution) {
      return new Run() {
        @Override
        public Completion execute(Consumer<ToolResult> progress) {
          execution.remoteExecutions().confirmExit(tool.remoteExecutionId());
          entered.countDown();
          try {
            assertTrue(finish.await(WAIT_SECONDS, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
          }
          var upload = tool.upload();
          ResourceRef resource =
              new ResourceRef(
                  ResourceRef.blobUploadUri(upload.uploadId()),
                  upload.mediaType(),
                  upload.filename(),
                  upload.sizeBytes(),
                  upload.sha256());
          return new Succeeded(
              new ToolSuccess(
                  new ToolResult(
                      "call-0", List.of(new ResourceResultContent(resource)), false, "{}")));
        }

        @Override
        public void close() {}
      };
    }
  }
}
