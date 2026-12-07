package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.SessionCwdProbe;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.Role;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Real PostgreSQL ordering contract for Thread command acceptance versus ChatSpace member
 * revocation.
 */
class ChatSpaceMemberRevocationTurnPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final long LOCK_WAIT_TIMEOUT_SECONDS = 20;
  private static final String ORIGIN = "http://localhost";
  private static final String PASSWORD = "thread-revoke-http-test-password";
  private static final String CWD = "/workspace";
  private static final UUID ENVIRONMENT_ID =
      UUID.fromString("11111111-1111-4111-8111-111111111111");

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter filter;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares chatSpaceShares;

  @MockitoBean private SessionCwdProbe sessionCwdProbe;
  @MockitoBean private EnvironmentDaemonServer capabilityTransport;

  private MockMvc mvc;
  private Cookie adminCookie;

  @BeforeEach
  void configure() {
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    var admin =
        accounts.login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD);
    adminCookie = cookie(admin.token());
  }

  /**
   * A command that holds the member lock commits before a queued revoke, so the command is durable.
   */
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  void commandAcceptanceWinsBeforeMemberRevocation() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    ExecutorService requests = Executors.newFixedThreadPool(2);
    Future<MvcResult> command = null;
    Future<MvcResult> revoke = null;
    try (Connection threadBarrier = connection()) {
      threadBarrier.setAutoCommit(false);
      threadBarrier.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      try (PreparedStatement lock =
          threadBarrier.prepareStatement("select id from environment where id = ? for update")) {
        lock.setObject(1, ENVIRONMENT_ID);
        try (ResultSet result = lock.executeQuery()) {
          assertTrue(result.next());
        }
      }
      int threadBarrierPid = backendPid(threadBarrier);
      UUID idempotencyKey = UUID.randomUUID();
      command =
          requests.submit(
              () ->
                  mvc.perform(
                          post(turnPath(scenario.threadId()))
                              .cookie(scenario.memberCookie())
                              .header("Origin", ORIGIN)
                              .header("Idempotency-Key", idempotencyKey.toString())
                              .contentType("application/json")
                              .content(appendBody(scenario.turnId())))
                      .andReturn());
      int commandPid = awaitBlockedQuery("from environment where id =", threadBarrierPid);

      revoke =
          requests.submit(
              () ->
                  mvc.perform(
                          delete(memberPath(scenario.spaceId(), scenario.memberId()))
                              .cookie(adminCookie)
                              .header("Origin", ORIGIN))
                      .andReturn());
      awaitBlockedQuery("from chat_space where id =", commandPid);

      threadBarrier.commit();
      assertEquals(
          200,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          200, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      assertAcceptedCommand(scenario.threadId(), before, idempotencyKey);
      ThreadState after = threadState(scenario.threadId());
      assertEquals(before.nextCommandSequence() + 1, after.nextCommandSequence());
      assertEquals(before.version() + 2, after.version());
      assertEquals(before.commandCount() + 1, after.commandCount());
      assertRevocationStoppedTurn(before, after);
    } finally {
      if (command != null && !command.isDone()) {
        command.cancel(true);
      }
      if (revoke != null && !revoke.isDone()) {
        revoke.cancel(true);
      }
      requests.shutdownNow();
      assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  /**
   * A queued revoke holds precedence over a later membership lock request; no command side effect
   * survives.
   */
  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  void memberRevocationWinsBeforeCommandAcceptance() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    ExecutorService requests = Executors.newFixedThreadPool(2);
    Future<MvcResult> command = null;
    Future<MvcResult> revoke = null;
    try (Connection membershipBarrier = connection()) {
      membershipBarrier.setAutoCommit(false);
      membershipBarrier.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
      try (PreparedStatement lock =
          membershipBarrier.prepareStatement(
              "select user_id from chat_space_member where chat_space_id = ? and user_id = ? for update")) {
        lock.setObject(1, scenario.spaceId());
        lock.setObject(2, scenario.memberId());
        try (ResultSet result = lock.executeQuery()) {
          assertTrue(result.next());
        }
      }
      int membershipBarrierPid = backendPid(membershipBarrier);
      revoke =
          requests.submit(
              () ->
                  mvc.perform(
                          delete(memberPath(scenario.spaceId(), scenario.memberId()))
                              .cookie(adminCookie)
                              .header("Origin", ORIGIN))
                      .andReturn());
      int revokePid = awaitBlockedQuery("delete from chat_space_member", membershipBarrierPid);

      UUID idempotencyKey = UUID.randomUUID();
      command =
          requests.submit(
              () ->
                  mvc.perform(
                          post(turnPath(scenario.threadId()))
                              .cookie(scenario.memberCookie())
                              .header("Origin", ORIGIN)
                              .header("Idempotency-Key", idempotencyKey.toString())
                              .contentType("application/json")
                              .content(appendBody(scenario.turnId())))
                      .andReturn());
      awaitBlockedQuery("from chat_space where id =", revokePid);

      membershipBarrier.commit();
      assertEquals(
          200, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          404,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      ThreadState after = threadState(scenario.threadId());
      assertEquals(before.nextCommandSequence(), after.nextCommandSequence());
      assertEquals(before.commandCount(), after.commandCount());
      assertEquals(before.version() + 1, after.version());
      assertRevocationStoppedTurn(before, after);
      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from harness_thread_command where thread_id = ? and idempotency_key = ?",
              Integer.class,
              scenario.threadId(),
              idempotencyKey));
    } finally {
      if (command != null && !command.isDone()) {
        command.cancel(true);
      }
      if (revoke != null && !revoke.isDone()) {
        revoke.cancel(true);
      }
      requests.shutdownNow();
      assertTrue(requests.awaitTermination(5, TimeUnit.SECONDS));
    }
  }

  /**
   * Keep the existing-session contract covered at the production boundary: an actual accepted turn
   * opened by a different actor is stopped when its owner unshares the environment.
   */
  @Test
  void unsharingEnvironmentStopsOpenSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    UUID administratorId = WebAccountTestFixture.adminUserId(jdbc);

    chatSpaceShares.unshare(
        administratorId, scenario.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_environment where chat_space_id = ? and environment_id = ?",
            Integer.class,
            scenario.spaceId(),
            ENVIRONMENT_ID));
    ThreadState after = threadState(scenario.threadId());
    assertRevocationStoppedTurn(before, after);
  }

  // Deleting the active Agent must not revoke access; real HTTP archive stops the accepted turn.
  @Test
  void deletingActiveAgentPreservesAcceptedTurnUntilArchive() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    UUID owner = WebAccountTestFixture.adminUserId(jdbc);
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            owner);
    long version =
        jdbc.queryForObject("select version from agent where id = ?", Long.class, agentId);

    MvcResult deleteResponse =
        mvc.perform(
                delete("/api/platform/agents/default-assistant")
                    .cookie(adminCookie)
                    .header("Origin", ORIGIN)
                    .param("expectedVersion", Long.toString(version)))
            .andExpect(status().isConflict())
            .andReturn();
    assertEquals("AGENT_NOT_ARCHIVED", json(deleteResponse).path("reason").asText());
    assertEquals(before, threadState(scenario.threadId()));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from chat_space_agent where chat_space_id = ? and agent_id = ?",
            Integer.class,
            scenario.spaceId(),
            agentId));

    mvc.perform(
            post("/api/platform/agents/default-assistant/archive")
                .cookie(adminCookie)
                .header("Origin", ORIGIN)
                .param("expectedVersion", Long.toString(version)))
        .andExpect(status().isNoContent());

    assertRevocationStoppedTurn(before, threadState(scenario.threadId()));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_agent where chat_space_id = ? and agent_id = ?",
            Integer.class,
            scenario.spaceId(),
            agentId));
  }

  // The shared Environment revokes its accepted turn, but the placement remains a live reference.
  @Test
  void archivingEnvironmentStopsAcceptedSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    String path = "/api/platform/environments/" + ENVIRONMENT_ID;
    mvc.perform(
            post(path + "/archive")
                .cookie(adminCookie)
                .header("Origin", ORIGIN)
                .contentType("application/json")
                .content("{\"expectedVersion\":\"0\"}"))
        .andExpect(status().isOk());
    assertRevocationStoppedTurn(before, threadState(scenario.threadId()));
    MvcResult rejected =
        mvc.perform(
                delete(path)
                    .cookie(adminCookie)
                    .header("Origin", ORIGIN)
                    .param("expectedVersion", "1"))
            .andExpect(status().isConflict())
            .andReturn();
    assertEquals("in_use", json(rejected).path("code").asText());
  }

  // The actor remains enabled; the frozen authorization used the disabled owner's assets.
  @Test
  void disablingAssetOwnerStopsAnotherActorsAcceptedSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    accounts.create("revocation-backup-admin", PASSWORD, StudioRole.ADMIN);
    UUID owner = WebAccountTestFixture.adminUserId(jdbc);

    accounts.update(owner, null, null, null, false);

    assertRevocationStoppedTurn(before, threadState(scenario.threadId()));
    assertTrue(accounts.summaries(List.of(scenario.memberId())).getFirst().enabled());
  }

  private Scenario createScenario() throws Exception {
    String username = "thread-revoke-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, PASSWORD, StudioRole.USER);
    Cookie memberCookie = cookie(accounts.login(username, PASSWORD).token());
    UUID administratorId = WebAccountTestFixture.adminUserId(jdbc);
    UUID agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            administratorId);
    jdbc.update(
        "insert into environment (id, owner_user_id, name, daemon_config) values (?, ?, 'thread-race', '{}'::jsonb)",
        ENVIRONMENT_ID,
        administratorId);
    var space = chatSpaces.create(administratorId, "Thread race");
    chatSpaces.putMember(administratorId, space.id(), member.id(), Role.MEMBER);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.AGENT, agentId);
    when(sessionCwdProbe.probe(EnvironmentId.of(ENVIRONMENT_ID), CWD))
        .thenReturn(SessionCwdProbe.Outcome.VALID);

    String sessionBody =
        mapper.writeValueAsString(
            Map.of(
                "title", "Thread session",
                "environmentId", ENVIRONMENT_ID,
                "cwd", CWD,
                "agentId", agentId));
    JsonNode session =
        json(
            mvc.perform(
                    post("/api/chat-spaces/" + space.id() + "/sessions")
                        .cookie(memberCookie)
                        .header("Origin", ORIGIN)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content(sessionBody))
                .andExpect(status().isOk())
                .andReturn());
    UUID threadId = UUID.fromString(session.path("threadId").asText());
    UUID headEntryId =
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id = ?", UUID.class, threadId);
    when(capabilityTransport.invoke(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(1);
              EnvironmentCapabilityExecutionListener listener = invocation.getArgument(2);
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(),
                      false,
                      "{\"skills\":[],\"rules\":[],\"missingSkillNames\":[]}"));
              return mock(EnvironmentCapabilityExecutionHandle.class);
            });
    MvcResult turnResponse =
        mvc.perform(
                post(turnPath(threadId))
                    .cookie(memberCookie)
                    .header("Origin", ORIGIN)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType("application/json")
                    .content(startBody(headEntryId, agentId)))
            .andReturn();
    assertEquals(
        200,
        turnResponse.getResponse().getStatus(),
        turnResponse.getResponse().getContentAsString());
    JsonNode turn = json(turnResponse);
    UUID turnId = UUID.fromString(turn.path("turnId").asText());
    // The revocation key must be the space through which the HTTP turn was actually accepted.
    assertEquals(
        space.id(),
        jdbc.queryForObject(
            """
            select ((payload #>> '{identity,authorizationSource}')::jsonb ->> 'spaceId')::uuid
            from harness_thread_command where thread_id = ? and command_type = 'USER_MESSAGE'
            """,
            UUID.class,
            threadId));
    return new Scenario(space.id(), member.id(), memberCookie, threadId, turnId);
  }

  private void assertAcceptedCommand(UUID threadId, ThreadState before, UUID idempotencyKey) {
    Long sequence =
        jdbc.queryForObject(
            "select sequence from harness_thread_command where thread_id = ? and idempotency_key = ?",
            Long.class,
            threadId,
            idempotencyKey);
    assertEquals(before.nextCommandSequence(), sequence.longValue());
    assertEquals(
        "USER_MESSAGE",
        jdbc.queryForObject(
            "select command_type from harness_thread_command where thread_id = ? and sequence = ?",
            String.class,
            threadId,
            sequence));
    assertTrue(
        jdbc.queryForObject(
                "select payload::text from harness_thread_command where thread_id = ? and sequence = ?",
                String.class,
                threadId,
                sequence)
            .contains("Concurrent input"));
    assertEquals(
        1,
        jdbc.queryForObject(
            """
            select count(*)
            from harness_thread_command
            where thread_id = ? and sequence = ?
              and applied_entry_id is null
              and cancelled_at is not null
            """,
            Integer.class,
            threadId,
            sequence));
  }

  private static void assertRevocationStoppedTurn(ThreadState before, ThreadState after) {
    assertTrue(after.entryCount() > before.entryCount());
    assertFalse(before.headEntryId().equals(after.headEntryId()));
    assertEquals(0, after.threadWakeVersion());
  }

  private ThreadState threadState(UUID threadId) {
    ThreadRow row =
        jdbc.queryForObject(
            "select next_command_sequence, version, head_entry_id from harness_thread where id = ?",
            (result, index) ->
                new ThreadRow(
                    result.getLong("next_command_sequence"),
                    result.getLong("version"),
                    result.getObject("head_entry_id", UUID.class)),
            threadId);
    long commandCount =
        jdbc.queryForObject(
            "select count(*) from harness_thread_command where thread_id = ?",
            Long.class,
            threadId);
    long entryCount =
        jdbc.queryForObject(
            "select count(*) from harness_entry where session_id = (select session_id from harness_thread where id = ?)",
            Long.class,
            threadId);
    long threadWakeVersion =
        jdbc.queryForObject(
            """
            select coalesce((select wake_version from durable_work
                             where target_type = 'THREAD' and target_id = ?), 0)
            """,
            Long.class,
            threadId);
    return new ThreadState(
        row.nextCommandSequence(),
        row.version(),
        row.headEntryId(),
        commandCount,
        entryCount,
        threadWakeVersion);
  }

  private void assertMembershipRemoved(Scenario scenario) {
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_member where chat_space_id = ? and user_id = ?",
            Integer.class,
            scenario.spaceId(),
            scenario.memberId()));
  }

  private int awaitBlockedQuery(String queryFragment, int blockerPid) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOCK_WAIT_TIMEOUT_SECONDS);
    String sql =
        """
        select activity.pid
        from pg_stat_activity activity
        where activity.datname = current_database()
          and activity.state = 'active'
          and activity.wait_event_type = 'Lock'
          and activity.query ilike ?
          and ? = any(pg_blocking_pids(activity.pid))
        order by activity.query_start
        limit 1
        """;
    try (Connection monitor = connection();
        PreparedStatement statement = monitor.prepareStatement(sql)) {
      statement.setQueryTimeout((int) LOCK_WAIT_TIMEOUT_SECONDS);
      while (System.nanoTime() < deadline) {
        statement.setString(1, "%" + queryFragment + "%");
        statement.setInt(2, blockerPid);
        try (ResultSet result = statement.executeQuery()) {
          if (result.next()) {
            return result.getInt(1);
          }
        }
        Thread.onSpinWait();
      }
    }
    throw new AssertionError(
        "No PostgreSQL lock waiter for query '"
            + queryFragment
            + "' blocked by backend "
            + blockerPid);
  }

  private static int backendPid(Connection connection) throws Exception {
    try (PreparedStatement statement = connection.prepareStatement("select pg_backend_pid()")) {
      try (ResultSet result = statement.executeQuery()) {
        result.next();
        return result.getInt(1);
      }
    }
  }

  private static Connection connection() throws Exception {
    return DriverManager.getConnection(sharedJdbcUrl(), sharedJdbcUsername(), sharedJdbcPassword());
  }

  private static String turnPath(UUID threadId) {
    return "/api/harness/threads/" + threadId + "/turns";
  }

  private static String memberPath(UUID spaceId, UUID memberId) {
    return "/api/chat-spaces/" + spaceId + "/members/" + memberId;
  }

  private static String startBody(UUID headEntryId, UUID agentId) {
    return "{\"expectedHeadEntryId\":\"%s\",\"agentId\":\"%s\",".formatted(headEntryId, agentId)
        + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"Initial turn\"}]}";
  }

  private static String appendBody(UUID turnId) {
    return "{\"turnId\":\"%s\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Concurrent input\"}]}"
        .formatted(turnId);
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private static Cookie cookie(String token) {
    return new Cookie(StudioBrowserSession.COOKIE, token);
  }

  private record Scenario(
      UUID spaceId, UUID memberId, Cookie memberCookie, UUID threadId, UUID turnId) {}

  private record ThreadRow(long nextCommandSequence, long version, UUID headEntryId) {}

  private record ThreadState(
      long nextCommandSequence,
      long version,
      UUID headEntryId,
      long commandCount,
      long entryCount,
      long threadWakeVersion) {}
}
