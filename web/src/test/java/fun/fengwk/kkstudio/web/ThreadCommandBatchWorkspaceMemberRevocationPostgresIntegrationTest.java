package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Real PostgreSQL ordering contract for Thread command acceptance versus Workspace member
 * revocation.
 */
class ThreadCommandBatchWorkspaceMemberRevocationPostgresIntegrationTest
    extends WebPostgresTestSupport {
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final long LOCK_WAIT_TIMEOUT_SECONDS = 20;
  private static final String ORIGIN = "http://localhost";
  private static final String PASSWORD = "thread-revoke-http-test-password";

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter filter;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;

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
          threadBarrier.prepareStatement("select id from harness_thread where id = ? for update")) {
        lock.setObject(1, scenario.threadId());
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
                          post(commandPath(scenario.threadId()))
                              .cookie(scenario.memberCookie())
                              .header("Origin", ORIGIN)
                              .header("Idempotency-Key", idempotencyKey.toString())
                              .contentType("application/json")
                              .content(commandBody(idempotencyKey)))
                      .andReturn());
      int commandPid = awaitBlockedQuery("harness_thread%for update", threadBarrierPid);

      revoke =
          requests.submit(
              () ->
                  mvc.perform(
                          delete(memberPath(scenario.workspaceId(), scenario.memberId()))
                              .cookie(adminCookie)
                              .header("Origin", ORIGIN))
                      .andReturn());
      awaitBlockedQuery("delete from workspace_member", commandPid);

      threadBarrier.commit();
      assertEquals(
          202,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          204, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      assertAcceptedCommand(scenario.threadId(), before, idempotencyKey);
      ThreadState after = threadState(scenario.threadId());
      assertEquals(before.nextCommandSequence() + 1, after.nextCommandSequence());
      assertEquals(before.version() + 1, after.version());
      assertEquals(before.commandCount() + 1, after.commandCount());
      assertEquals(before.entryCount(), after.entryCount());
      assertEquals(before.headEntryId(), after.headEntryId());
      assertEquals(before.threadWakeVersion() + 1, after.threadWakeVersion());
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
              "select user_id from workspace_member where workspace_id = ? and user_id = ? for update")) {
        lock.setObject(1, scenario.workspaceId());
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
                          delete(memberPath(scenario.workspaceId(), scenario.memberId()))
                              .cookie(adminCookie)
                              .header("Origin", ORIGIN))
                      .andReturn());
      int revokePid = awaitBlockedQuery("delete from workspace_member", membershipBarrierPid);

      UUID idempotencyKey = UUID.randomUUID();
      command =
          requests.submit(
              () ->
                  mvc.perform(
                          post(commandPath(scenario.threadId()))
                              .cookie(scenario.memberCookie())
                              .header("Origin", ORIGIN)
                              .header("Idempotency-Key", idempotencyKey.toString())
                              .contentType("application/json")
                              .content(commandBody(idempotencyKey)))
                      .andReturn());
      awaitBlockedQuery("workspace_member%for share", revokePid);

      membershipBarrier.commit();
      assertEquals(
          204, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          404,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      assertEquals(before, threadState(scenario.threadId()));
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

  private Scenario createScenario() throws Exception {
    String username = "thread-revoke-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, PASSWORD, StudioRole.USER);
    Cookie memberCookie = cookie(accounts.login(username, PASSWORD).token());
    JsonNode workspace =
        json(
            mvc.perform(
                    write(
                        post("/api/admin/workspaces"),
                        UUID.randomUUID().toString(),
                        "{\"title\":\"Thread race\",\"rootFolderName\":\"Root\","
                            + "\"defaultAgentName\":\"default-assistant\"}"))
                .andExpect(status().isOk())
                .andReturn());
    UUID workspaceId = UUID.fromString(workspace.path("id").asText());
    mvc.perform(admin(put(memberPath(workspaceId, member.id())))).andExpect(status().isNoContent());

    String workspacePath = "/api/workspaces/" + workspaceId;
    JsonNode tree =
        json(
            mvc.perform(get(workspacePath + "/tree").cookie(memberCookie))
                .andExpect(status().isOk())
                .andReturn());
    String folderId = tree.at("/folders/0/id").asText();
    JsonNode session =
        json(
            mvc.perform(
                    post(workspacePath + "/sessions")
                        .cookie(memberCookie)
                        .header("Origin", ORIGIN)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content(
                            "{\"folderId\":\"%s\",\"message\":[{\"type\":\"TEXT\",\"text\":\"Initial\"}]}"
                                .formatted(folderId)))
                .andExpect(status().isOk())
                .andReturn());
    UUID threadId = UUID.fromString(session.path("threadId").asText());
    return new Scenario(workspaceId, member.id(), memberCookie, threadId);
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
              and stop_request_id is null
              and cancelled_at is null
            """,
            Integer.class,
            threadId,
            sequence));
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
            "select count(*) from workspace_member where workspace_id = ? and user_id = ?",
            Integer.class,
            scenario.workspaceId(),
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

  private MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
    return request.cookie(adminCookie).header("Origin", ORIGIN);
  }

  private MockHttpServletRequestBuilder write(
      MockHttpServletRequestBuilder request, String key, String body) {
    return admin(request)
        .header("Idempotency-Key", key)
        .contentType("application/json")
        .content(body);
  }

  private static String commandPath(UUID threadId) {
    return "/api/harness/threads/" + threadId + "/command-batches";
  }

  private static String memberPath(UUID workspaceId, UUID memberId) {
    return "/api/admin/workspaces/" + workspaceId + "/members/" + memberId;
  }

  private static String commandBody(UUID idempotencyKey) {
    return "{\"commands\":[{\"type\":\"USER_MESSAGE\",\"idempotencyKey\":\"%s\","
            .formatted(idempotencyKey)
        + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"Concurrent input\"}]}]}";
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private static Cookie cookie(String token) {
    return new Cookie(StudioBrowserSession.COOKIE, token);
  }

  private record Scenario(UUID workspaceId, UUID memberId, Cookie memberCookie, UUID threadId) {}

  private record ThreadRow(long nextCommandSequence, long version, UUID headEntryId) {}

  private record ThreadState(
      long nextCommandSequence,
      long version,
      UUID headEntryId,
      long commandCount,
      long entryCount,
      long threadWakeVersion) {}
}
