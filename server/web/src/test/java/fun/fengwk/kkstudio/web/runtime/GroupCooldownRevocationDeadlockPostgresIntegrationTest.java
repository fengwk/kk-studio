package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupConfigDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ModelGroupMemberDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Production PostgreSQL regression for the catalog-model/Harness-thread AB-BA lock inversion.
 *
 * <p>The real ChatSpace send, Task tool, dispatcher, catalog update, revocation and Work lifecycle
 * are exercised. Only the external Provider and Environment capability transport are controlled;
 * production code prepares and freezes the parent and delegated turn identities.
 */
@Import(GroupCooldownRevocationDeadlockPostgresIntegrationTest.GatewayConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class GroupCooldownRevocationDeadlockPostgresIntegrationTest extends WebPostgresTestSupport {

  private static final String CHILD_NAME = "ab-ba-child";
  private static final String CHILD_PROMPT = "wait-for-revocation-and-fail";
  private static final String GROUP_NAME = "ab-ba-group";
  private static final long WAIT_SECONDS = 30;

  @Autowired private ControlledModelGateway gateway;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private AgentService agents;
  @Autowired private ModelService models;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private EnvironmentHostQueries hostQueries;

  private final List<HarnessWorkDispatcher> dispatchers = new ArrayList<>();
  private final List<ExecutorService> executors = new ArrayList<>();

  @AfterEach
  void stopWorkers() throws Exception {
    gateway.releaseFailure();
    resetVerbosePostgresErrors();
    dispatchers.forEach(HarnessWorkDispatcher::stop);
    for (ExecutorService executor : executors) {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  @Test
  @Timeout(value = 90, unit = TimeUnit.SECONDS)
  void revocationAndGroupFailureUseCatalogBeforeHarnessLockOrder() throws Exception {
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    new HostStamp(
                        invocation.getArgument(0),
                        UUID.fromString("00000000-0000-4000-8000-000000000001"))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    enableVerbosePostgresErrors();

    UUID ownerId =
        jdbc.queryForObject(
            "select owner_user_id from agent where name = 'default-assistant'", UUID.class);
    UUID memberId =
        jdbc.queryForObject(
            "select id from model where owner_user_id = ? and name = 'acceptance-stub'",
            UUID.class,
            ownerId);
    ModelGroupMemberDTO member = new ModelGroupMemberDTO();
    member.setModelName("acceptance-stub");
    member.setVariant("default");
    ModelGroupConfigDTO groupConfig = new ModelGroupConfigDTO();
    groupConfig.setMembers(List.of(member));
    groupConfig.setFallbackStatusCodes(List.of(503));
    groupConfig.setCooldownSeconds(600);
    ModelGroupCreateDTO groupCreate = new ModelGroupCreateDTO();
    groupCreate.setName(GROUP_NAME);
    groupCreate.setGroup(groupConfig);
    ModelDTO group = models.createModel(ownerId, groupCreate);
    assertEquals(
        memberId,
        jdbc.queryForObject(
            "select member_model_id from model_group_member where group_model_id = ?",
            UUID.class,
            group.getId()));

    AgentDTO child =
        agents.createAgent(ownerId, builtinAgent(CHILD_NAME, group.getId(), List.of()));
    AgentDTO parent =
        agents.createAgent(
            ownerId, builtinAgent("ab-ba-parent", group.getId(), List.of(child.getId())));
    ChatSpaceService.Space space = chatSpaces.create(ownerId, "AB-BA regression");
    UUID environmentId = UUID.randomUUID();
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, config)
        values (?, ?, ?, repeat('a', 64), '{}'::jsonb)
        """,
        environmentId,
        ownerId,
        "ab-ba-environment");

    UUID parentThreadId =
        sessionCreation
            .create(
                ownerId,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "AB-BA regression",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    parent.getId(),
                    List.of(new HarnessUserMessageContentDTO.TextDTO("start real child task"))))
            .threadId();

    startDispatcher();
    UUID childThreadId = null;
    UUID parentId = parent.getId();
    long deadlocksBefore = deadlockCount();
    long edgeLockToken = UUID.randomUUID().getMostSignificantBits();
    String triggerFunction = "ab_ba_gate_fn";
    String triggerName = "ab_ba_gate";
    ExecutorService actors = Executors.newFixedThreadPool(1);
    executors.add(actors);
    Future<?> revoke = null;
    try (Connection gate = connection()) {
      gate.setAutoCommit(true);
      try (PreparedStatement lock = gate.prepareStatement("select pg_advisory_lock(?)")) {
        lock.setLong(1, edgeLockToken);
        lock.execute();
      }
      int gatePid = backendPid(gate);
      installEdgeGate(triggerName, triggerFunction, parentId, child.getId(), edgeLockToken);

      assertTrue(
          gateway.parentStarted.await(WAIT_SECONDS, TimeUnit.SECONDS),
          () -> "parent Provider call did not start; pipeline=" + pipelineState(parentThreadId));
      assertTrue(
          gateway.childStarted.await(WAIT_SECONDS, TimeUnit.SECONDS),
          () -> "child Provider call did not start; pipeline=" + pipelineState(parentThreadId));
      childThreadId =
          jdbc.queryForObject(
              "select child_thread_id from harness_thread_join where parent_thread_id = ?",
              UUID.class,
              parentThreadId);
      assertEquals(
          "RUNNING",
          jdbc.queryForObject(
              "select status from builtin_model_invocation where thread_id = ?",
              String.class,
              childThreadId));
      UUID childInvocationId =
          jdbc.queryForObject(
              "select id from builtin_model_invocation where thread_id = ?",
              UUID.class,
              childThreadId);

      revoke =
          actors.submit(
              () ->
                  agents.updateAgent(
                      ownerId,
                      parent.getId(),
                      builtinAgentUpdate(parent.getVersion(), group.getId())));
      int agentPid = awaitBlockedBy(gatePid);

      gateway.releaseFailure();
      int groupWaiterPid = awaitBlockedQuery("select version from model", agentPid);
      assertTrue(groupWaiterPid > 0, "group failure must wait on the revocation's GROUP row lock");
      boolean childThreadLockWasFree = probeChildThreadLock(childThreadId);

      unlock(gate, edgeLockToken);
      Exception revocationFailure = null;
      try {
        revoke.get(WAIT_SECONDS, TimeUnit.SECONDS);
      } catch (ExecutionException failure) {
        revocationFailure = failure;
      }
      awaitNoGroupLockWaiter();
      long deadlocksAfter = deadlockCount();
      String deadlockLog = deadlockEvidence();
      if (deadlocksAfter > deadlocksBefore) {
        assertTrue(
            deadlockLog.contains("40P01"),
            () -> "deadlock counter increased without raw PostgreSQL SQLSTATE: " + deadlockLog);
      }
      assertEquals(
          deadlocksBefore,
          deadlocksAfter,
          () ->
              "PostgreSQL deadlock detected; observed graph: revocation A pid="
                  + agentPid
                  + " waits at the gate held by pid="
                  + gatePid
                  + ", failure B pid="
                  + groupWaiterPid
                  + " waits on A's GROUP row while child THREAD NOWAIT succeeded="
                  + childThreadLockWasFree
                  + "; server SQLSTATE evidence: "
                  + deadlockLog);
      assertNull(revocationFailure, "real AgentService revocation must commit");
      awaitChildSettled(childThreadId, childInvocationId);

      assertTrue(
          childThreadLockWasFree,
          "group failure must not hold the child THREAD while waiting for the GROUP model");
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from agent_subagent where agent_id = ? and subagent_id = ?",
              Integer.class,
              parentId,
              child.getId()));
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'MODEL' and target_id = ?",
              Integer.class,
              childInvocationId));
      assertTrue(gateway.childFailureReturned.await(WAIT_SECONDS, TimeUnit.SECONDS));

      String control =
          jdbc.queryForObject(
              "select execution_control from harness_thread where id = ?",
              String.class,
              childThreadId);
      int cooldownCount =
          jdbc.queryForObject(
              "select count(*) from model_group_cooldown where group_model_id = ?",
              Integer.class,
              group.getId());
      // Revocation runs in AFTER_COMMIT REQUIRES_NEW after the GROUP lock is released, so either
      // revocation stops the child turn or the waiting 503 failure commits its cooldown and closes
      // the turn first; both serializations stay deadlock-free and leave zero MODEL work.
      if ("STOPPED".equals(control)) {
        assertEquals(
            TurnEndReason.ACCESS_REVOKED,
            jdbc.queryForObject(
                """
            select (e.payload ->> 'reason')
            from harness_thread_stop_receipt r
            join harness_entry e on e.id = r.stopped_turn_end_entry_id
            where r.thread_id = ?
            """,
                (rs, rowNum) -> TurnEndReason.valueOf(rs.getString(1)),
                childThreadId));
        assertTrue(cooldownCount == 0 || cooldownCount == 1);
      } else {
        assertEquals("RUNNABLE", control);
        assertEquals(1, cooldownCount);
        assertTrue(hasTerminalTurnEnd(childThreadId));
      }
    } finally {
      gateway.releaseFailure();
      if (revoke != null && !revoke.isDone()) {
        revoke.cancel(true);
      }
      try (Connection cleanup = connection();
          Statement statement = cleanup.createStatement()) {
        statement.execute("drop trigger if exists " + triggerName + " on agent_subagent");
        statement.execute("drop function if exists " + triggerFunction + "()");
      }
      resetVerbosePostgresErrors();
    }
  }

  private AgentCreateDTO builtinAgent(String name, UUID modelId, List<UUID> subagentIds) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name);
    dto.setDriver("builtin");
    dto.setDefaultModelId(modelId);
    dto.setVariant(null);
    dto.setTools(List.of("task"));
    dto.setSubagentIds(subagentIds);
    return dto;
  }

  private AgentUpdateDTO builtinAgentUpdate(long version, UUID modelId) {
    AgentUpdateDTO dto = new AgentUpdateDTO();
    dto.setExpectedVersion(version);
    dto.setDriver("builtin");
    dto.setDefaultModelId(modelId);
    dto.setVariant(null);
    dto.setTools(List.of("task"));
    dto.setSubagentIds(List.of());
    return dto;
  }

  private HarnessWorkDispatcher startDispatcher() {
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(
            Duration.ofSeconds(45), Duration.ofMillis(20), Duration.ofMillis(20), 64);
    var drain = Executors.newSingleThreadExecutor();
    var workers = Executors.newFixedThreadPool(4);
    var poll = Executors.newSingleThreadScheduledExecutor();
    executors.add(drain);
    executors.add(workers);
    executors.add(poll);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drain,
            workers,
            poll,
            Map.of(
                WorkTargetType.THREAD, threadProcessor::process,
                BuiltinWorkType.MODEL, modelProcessor::process,
                WorkTargetType.TOOL, toolProcessor::process));
    dispatchers.add(dispatcher);
    dispatcher.start();
    return dispatcher;
  }

  private void installEdgeGate(
      String triggerName, String functionName, UUID parentId, UUID childId, long key)
      throws SQLException {
    try (Connection connection = connection();
        Statement statement = connection.createStatement()) {
      statement.execute(
          "create function "
              + functionName
              + "() returns trigger language plpgsql as $$ begin "
              + "if old.agent_id = '"
              + parentId
              + "'::uuid and old.subagent_id = '"
              + childId
              + "'::uuid then perform pg_advisory_xact_lock("
              + key
              + "); end if; return old; end $$");
      statement.execute(
          "create trigger "
              + triggerName
              + " after delete on agent_subagent for each row execute function "
              + functionName
              + "()");
    }
  }

  private int awaitBlockedBy(int blockerPid) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      try (Connection connection = connection();
          PreparedStatement query =
              connection.prepareStatement(
                  "select pid from pg_stat_activity where datname = current_database() and state = 'active' "
                      + "and wait_event_type = 'Lock' and ? = any(pg_blocking_pids(pid))")) {
        query.setInt(1, blockerPid);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
        }
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("revocation did not block on the advisory gate");
  }

  private int awaitBlockedQuery(String fragment, int blockerPid) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      try (Connection connection = connection();
          PreparedStatement query =
              connection.prepareStatement(
                  "select pid from pg_stat_activity where datname = current_database() and state = 'active' "
                      + "and wait_event_type = 'Lock' and query ilike ? "
                      + "and ? = any(pg_blocking_pids(pid))")) {
        query.setString(1, "%" + fragment + "%");
        query.setInt(2, blockerPid);
        try (ResultSet rows = query.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
        }
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("no query containing '" + fragment + "' blocked on pid " + blockerPid);
  }

  private boolean probeChildThreadLock(UUID childThreadId) throws SQLException {
    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try (PreparedStatement query =
          connection.prepareStatement(
              "select id from harness_thread where id = ? for update nowait")) {
        query.setObject(1, childThreadId);
        query.executeQuery().close();
        connection.rollback();
        return true;
      } catch (SQLException error) {
        connection.rollback();
        if ("55P03".equals(error.getSQLState())) {
          return false;
        }
        throw error;
      }
    }
  }

  private void awaitChildSettled(UUID threadId, UUID invocationId) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      Integer modelWork =
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'MODEL' and target_id = ?",
              Integer.class,
              invocationId);
      if (modelWork != null && modelWork == 0) {
        String control =
            jdbc.queryForObject(
                "select execution_control from harness_thread where id = ?",
                String.class,
                threadId);
        if ("STOPPED".equals(control) || hasTerminalTurnEnd(threadId)) {
          return;
        }
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("child thread did not settle after revocation: " + threadId);
  }

  private boolean hasTerminalTurnEnd(UUID threadId) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            """
            select exists (
              select 1
              from harness_thread t
              join harness_entry e on e.session_id = t.session_id
              where t.id = ?
                and e.kind = 'TURN_END'
                and e.payload ->> 'continueModel' = 'false'
            )
            """,
            Boolean.class,
            threadId));
  }

  private void awaitNoGroupLockWaiter() throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      Integer count =
          jdbc.queryForObject(
              "select count(*) from pg_stat_activity where datname = current_database() "
                  + "and wait_event_type = 'Lock' and query ilike '%select version from model%'",
              Integer.class);
      if (count != null && count == 0) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("group cooldown waiter did not finish");
  }

  private String pipelineState(UUID parentThreadId) {
    return "threads="
        + jdbc.queryForList(
            "select id, execution_control, head_entry_id from harness_thread where root_thread_id = ?",
            parentThreadId)
        + ", work="
        + jdbc.queryForList("select target_kind, target_id, lease_token from durable_work")
        + ", invocations="
        + jdbc.queryForList("select id, thread_id, status from builtin_model_invocation")
        + ", joins="
        + jdbc.queryForList("select * from harness_thread_join")
        + ", entries="
        + jdbc.queryForList(
            "select kind, payload from harness_entry where session_id in "
                + "(select session_id from harness_thread where root_thread_id = ?) order by sequence",
            parentThreadId)
        + ", tools="
        + jdbc.queryForList("select * from harness_tool_invocation");
  }

  private long deadlockCount() {
    return jdbc.queryForObject(
        "select deadlocks from pg_stat_database where datname = current_database()", Long.class);
  }

  private String deadlockEvidence() {
    return sharedPostgresLogs()
        .lines()
        .filter(line -> line.contains("40P01") || line.toLowerCase().contains("deadlock detected"))
        .reduce((left, right) -> left + System.lineSeparator() + right)
        .orElse("no verbose PostgreSQL deadlock log entry found");
  }

  private void unlock(Connection gate, long key) throws SQLException {
    try (PreparedStatement unlock = gate.prepareStatement("select pg_advisory_unlock(?)")) {
      unlock.setLong(1, key);
      unlock.execute();
    }
  }

  private int backendPid(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("select pg_backend_pid()")) {
      rows.next();
      return rows.getInt(1);
    }
  }

  private Connection connection() throws SQLException {
    return DriverManager.getConnection(sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
  }

  private void enableVerbosePostgresErrors() throws SQLException {
    try (Connection connection = connection();
        Statement statement = connection.createStatement()) {
      statement.execute("alter system set log_error_verbosity = 'verbose'");
      statement.execute("select pg_reload_conf()");
    }
  }

  private void resetVerbosePostgresErrors() throws SQLException {
    try (Connection connection = connection();
        Statement statement = connection.createStatement()) {
      statement.execute("alter system reset log_error_verbosity");
      statement.execute("select pg_reload_conf()");
    }
  }

  static class GatewayConfiguration {
    @Bean
    @Primary
    SkillRelay testSkillRelay() {
      return mock(SkillRelay.class);
    }

    @Bean
    @Primary
    EnvironmentHostQueries controlledHostQueries() {
      return mock(EnvironmentHostQueries.class);
    }

    @Bean
    @Primary
    ControlledModelGateway controlledModelGateway() {
      return new ControlledModelGateway();
    }
  }

  static class ControlledModelGateway implements ModelGateway {
    private static final ModelUsage USAGE = new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
    private final AtomicInteger parentCalls = new AtomicInteger();
    private final CountDownLatch parentStarted = new CountDownLatch(1);
    private final CountDownLatch childStarted = new CountDownLatch(1);
    private final CountDownLatch failureReleased = new CountDownLatch(1);
    private final CountDownLatch childFailureReturned = new CountDownLatch(1);

    @Override
    public Admission admit(Execution execution) {
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          if (isChildRequest(execution.request())) {
            childStarted.countDown();
            try {
              if (!failureReleased.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException(
                    "timed out waiting to release child Provider failure");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new IllegalStateException("child Provider was interrupted", interrupted);
            }
            childFailureReturned.countDown();
            return new Failed(
                new ModelInvocationError(ProviderErrorKind.TRANSIENT, "upstream 503", 503));
          }
          parentStarted.countDown();
          if (parentCalls.getAndIncrement() == 0) {
            return new Succeeded(
                new ProviderCompletion(
                    new ProviderResponse(
                        null,
                        null,
                        List.of(
                            new ProviderToolCall(
                                "task-call",
                                "task",
                                "{\"title\":\"Review task\",\"subagent_type\":\""
                                    + CHILD_NAME
                                    + "\",\"prompt\":\""
                                    + CHILD_PROMPT
                                    + "\"}")),
                        GenerationStopReason.COMPLETE,
                        USAGE,
                        null,
                        null)));
          }
          return new Succeeded(
              new ProviderCompletion(
                  new ProviderResponse(
                      "parent done",
                      null,
                      List.of(),
                      GenerationStopReason.COMPLETE,
                      USAGE,
                      null,
                      null)));
        }

        @Override
        public void close() {}
      };
    }

    private boolean isChildRequest(ProviderRequest request) {
      for (ProviderMessage message : request.messages()) {
        if (message.role() != ProviderMessageRole.USER) {
          continue;
        }
        for (var block : message.contents()) {
          if (block instanceof ProviderTextBlock text && text.text().contains(CHILD_PROMPT)) {
            return true;
          }
        }
      }
      return false;
    }

    private void releaseFailure() {
      failureReleased.countDown();
    }
  }
}
