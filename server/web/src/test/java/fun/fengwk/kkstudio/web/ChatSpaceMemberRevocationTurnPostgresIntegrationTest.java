package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.store.HarnessExecutionEligibility;
import fun.fengwk.kkstudio.platform.harness.task.HarnessExecutionEligibilitySweep;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.studio.ChatSpaceService;
import fun.fengwk.kkstudio.studio.ChatSpaceShares;
import fun.fengwk.kkstudio.studio.SessionCwdProbe;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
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
  private static final Long ENVIRONMENT_ID = 9007199254741200L;

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter filter;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StudioAccountService accounts;
  @Autowired private ObjectMapper mapper;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private PostCommitDispatcher postCommitDispatcher;
  @Autowired private HarnessRuntime runtime;
  @Autowired private HarnessExecutionEligibility eligibility;

  @MockitoBean private SessionCwdProbe sessionCwdProbe;
  @MockitoBean private SkillRelay skills;
  @MockitoBean private EnvironmentHostQueries hostQueries;

  private MockMvc mvc;
  private Cookie adminCookie;

  @BeforeEach
  void configure() {
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), UUID.randomUUID())));
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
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
                              .content(appendBody(scenario.controlId())))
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
      awaitBlockedQuery("from space where id =", commandPid);

      threadBarrier.commit();
      assertEquals(
          200,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          200, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      ThreadState after = awaitRevocationStoppedTurn(scenario.threadId(), before, 2);
      assertAcceptedCommand(scenario.threadId(), before, idempotencyKey);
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
              "select user_id from space_member where space_id = ? and user_id = ? for update")) {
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
      int revokePid = awaitBlockedQuery("delete from space_member", membershipBarrierPid);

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
                              .content(appendBody(scenario.controlId())))
                      .andReturn());
      awaitBlockedQuery("from space where id =", revokePid);

      membershipBarrier.commit();
      assertEquals(
          200, revoke.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(
          404,
          command.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS).getResponse().getStatus());
      assertMembershipRemoved(scenario);
      ThreadState after = awaitRevocationStoppedTurn(scenario.threadId(), before, 1);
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

  private enum ScopeRevocation {
    MEMBER,
    AGENT_SHARE,
    ENVIRONMENT_SHARE
  }

  @ParameterizedTest
  @EnumSource(ScopeRevocation.class)
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  void delayedScopeRevocationKeepsBothTurnsAfterRestoration(ScopeRevocation revocation)
      throws Exception {
    Scenario oldTurn = createScenario();
    ThreadState oldBefore = threadState(oldTurn.threadId());
    assertTrue(oldBefore.threadWakeVersion() > 0);
    assertEquals(1, pendingUserMessages(oldTurn.threadId()));

    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch drained = new CountDownLatch(1);
    CompletableFuture<Void> release = new CompletableFuture<>();
    postCommitDispatcher.submit(
        "hold-member-revocation",
        () -> {
          entered.countDown();
          release.join();
        });
    Scenario newTurn;
    ThreadState newBefore;
    try {
      assertTrue(entered.await(10, TimeUnit.SECONDS), "Dispatcher barrier did not start");
      revokeAndRestore(revocation, oldTurn);
      newTurn =
          acceptSessionTurn(
              oldTurn.spaceId(), oldTurn.memberId(), oldTurn.memberCookie(), oldTurn.agentId());
      assertNotEquals(oldTurn.threadId(), newTurn.threadId());
      newBefore = threadState(newTurn.threadId());
      assertTrue(newBefore.threadWakeVersion() > 0);
      assertEquals(1, pendingUserMessages(newTurn.threadId()));
    } finally {
      postCommitDispatcher.submit("member-revocation-drained", drained::countDown);
      release.complete(null);
    }
    assertTrue(drained.await(10, TimeUnit.SECONDS), "Dispatcher did not drain member revocation");

    assertEquals(oldBefore, threadState(oldTurn.threadId()));
    assertEquals(1, pendingUserMessages(oldTurn.threadId()));
    assertAll(
        () -> assertEquals(newBefore, threadState(newTurn.threadId()), "New thread must not stop"),
        () ->
            assertEquals(
                1, pendingUserMessages(newTurn.threadId()), "New command must remain pending"));
  }

  private void revokeAndRestore(ScopeRevocation revocation, Scenario oldTurn) throws Exception {
    Long owner = WebAccountTestFixture.adminUserId(jdbc);
    switch (revocation) {
      case MEMBER -> {
        mvc.perform(
                delete(memberPath(oldTurn.spaceId(), oldTurn.memberId()))
                    .cookie(adminCookie)
                    .header("Origin", ORIGIN))
            .andExpect(status().isOk());
        assertMembershipRemoved(oldTurn);
        chatSpaces.putMember(owner, oldTurn.spaceId(), oldTurn.memberId(), Role.MEMBER);
      }
      case AGENT_SHARE -> {
        chatSpaceShares.unshare(owner, oldTurn.spaceId(), AssetKind.AGENT, oldTurn.agentId());
        chatSpaceShares.share(owner, oldTurn.spaceId(), AssetKind.AGENT, oldTurn.agentId());
      }
      case ENVIRONMENT_SHARE -> {
        chatSpaceShares.unshare(owner, oldTurn.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
        chatSpaceShares.share(owner, oldTurn.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
      }
    }
  }

  @Test
  void roleChangeAndRepeatedShareKeepTheOriginalGrant() throws Exception {
    var turn = createScenario();
    Long owner = WebAccountTestFixture.adminUserId(jdbc);
    var before = threadState(turn.threadId());
    chatSpaces.putMember(owner, turn.spaceId(), turn.memberId(), Role.OWNER);
    chatSpaceShares.share(owner, turn.spaceId(), AssetKind.AGENT, turn.agentId());
    chatSpaceShares.share(owner, turn.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertEquals(before, threadState(turn.threadId()));
    assertEquals(1, pendingUserMessages(turn.threadId()));
  }

  @ParameterizedTest
  @EnumSource(ScopeRevocation.class)
  void lostHintAfterRestoration(ScopeRevocation revocation) throws Exception {
    Scenario old = createScenario();
    Long owner = WebAccountTestFixture.adminUserId(jdbc);
    postCommitDispatcher.stop();
    try {
      revokeAndRestore(revocation, old);
    } finally {
      postCommitDispatcher.start();
    }
    Scenario fresh =
        acceptSessionTurn(old.spaceId(), old.memberId(), old.memberCookie(), old.agentId());
    chatSpaces.setArchived(
        owner,
        old.spaceId(),
        jdbc.queryForObject("select version from space where id=?", Long.class, old.spaceId()),
        true);
    var before = threadState(old.threadId());
    assertEquals(1, pendingUserMessages(old.threadId()));
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertEquals(before, threadState(old.threadId()));
    assertEquals(1, pendingUserMessages(old.threadId()));
    assertEquals(1, pendingUserMessages(fresh.threadId()));
  }

  private int pendingUserMessages(Long threadId) {
    return jdbc.queryForObject(
        """
        select count(*) from harness_thread_command
        where thread_id = ? and kind = 'USER_MESSAGE'
          and applied_entry_id is null and cancelled_at is null
        """,
        Integer.class,
        threadId);
  }

  /**
   * Keep the existing-session contract covered at the production boundary: an actual accepted turn
   * opened by a different actor is stopped when its owner unshares the environment.
   */
  @Test
  void unsharingEnvironmentStopsOpenSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    Long administratorId = WebAccountTestFixture.adminUserId(jdbc);

    chatSpaceShares.unshare(
        administratorId, scenario.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);

    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from space_environment where space_id = ? and environment_id = ?",
            Integer.class,
            scenario.spaceId(),
            ENVIRONMENT_ID));
    ThreadState after = awaitRevocationStoppedTurn(scenario.threadId(), before, 1);
    assertRevocationStoppedTurn(before, after);
    chatSpaceShares.share(
        administratorId, scenario.spaceId(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertEquals(after, threadState(scenario.threadId()));
  }

  // Deleting the active Agent must not revoke access; real HTTP archive stops the accepted turn.
  @Test
  void deletingActiveAgentPreservesAcceptedTurnUntilArchive() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    Long owner = WebAccountTestFixture.adminUserId(jdbc);
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
            owner);
    long version =
        jdbc.queryForObject("select version from agent where id = ?", Long.class, agentId);

    mvc.perform(
            delete("/api/platform/agents/" + agentId)
                .cookie(adminCookie)
                .header("Origin", ORIGIN)
                .param("expectedVersion", Long.toString(version)))
        .andExpect(status().isNoContent());

    assertRevocationStoppedTurn(before, awaitRevocationStoppedTurn(scenario.threadId(), before, 1));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from space_agent where space_id = ? and agent_id = ?",
            Integer.class,
            scenario.spaceId(),
            agentId));
  }

  // Deleting a referenced offline Environment soft-deletes it and stops its accepted session turn.
  @Test
  void deletingEnvironmentStopsAcceptedSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    String path = "/api/platform/environments/" + ENVIRONMENT_ID;
    mvc.perform(
            delete(path).cookie(adminCookie).header("Origin", ORIGIN).param("expectedVersion", "0"))
        .andExpect(status().isNoContent());
    assertRevocationStoppedTurn(before, awaitRevocationStoppedTurn(scenario.threadId(), before, 1));
    assertTrue(
        jdbc.queryForObject(
            "select deleted_at is not null from environment where id = ?",
            Boolean.class,
            ENVIRONMENT_ID));
  }

  // The actor remains enabled; the frozen authorization used the disabled owner's assets.
  @Test
  void disablingAssetOwnerStopsAnotherActorsAcceptedSessionTurn() throws Exception {
    Scenario scenario = createScenario();
    ThreadState before = threadState(scenario.threadId());
    accounts.create("revocation-backup-admin", PASSWORD, StudioRole.ADMIN);
    Long owner = WebAccountTestFixture.adminUserId(jdbc);

    accounts.update(owner, null, null, null, false);

    assertRevocationStoppedTurn(before, awaitRevocationStoppedTurn(scenario.threadId(), before, 1));
    assertTrue(
        accounts.list().stream()
            .filter(user -> user.id().equals(scenario.memberId()))
            .findFirst()
            .orElseThrow()
            .enabled());
  }

  @Test
  @Timeout(value = 60, unit = TimeUnit.SECONDS)
  void jobCancellationWaitsForMemberVisibilityLock() throws Exception {
    MemberSpace member = createMemberSpace();
    JsonNode session = createSession(member.spaceId(), member.cookie(), member.agentId());
    String path = "/api/harness/threads/" + session.path("threadId").asText() + "/jobs/cancel";
    try (var requests = Executors.newVirtualThreadPerTaskExecutor();
        Connection membership = connection()) {
      membership.setAutoCommit(false);
      try (PreparedStatement lock =
          membership.prepareStatement(
              "select role from space_member where space_id = ? and user_id = ? for update")) {
        lock.setLong(1, member.spaceId());
        lock.setLong(2, member.actorId());
        try (ResultSet row = lock.executeQuery()) {
          assertTrue(row.next());
        }
      }
      var cancellation =
          requests.submit(
              () ->
                  mvc.perform(
                          post(path)
                              .cookie(member.cookie())
                              .header("Origin", ORIGIN)
                              .contentType("application/json")
                              .content(
                                  "{\"source\":\"NATIVE\",\"jobId\":\"finished\",\"controlId\":\"1\"}"))
                      .andReturn());
      awaitBlockedQuery("from space_member where space_id", backendPid(membership));
      membership.commit();
      MvcResult result = cancellation.get(REQUEST_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
      assertEquals(404, result.getResponse().getStatus());
      assertEquals("Job not found", json(result).path("detail").asText());
    }
  }

  private Scenario createScenario() throws Exception {
    MemberSpace member = createMemberSpace();
    return acceptSessionTurn(member.spaceId(), member.actorId(), member.cookie(), member.agentId());
  }

  private record MemberSpace(Long spaceId, Long actorId, Cookie cookie, Long agentId) {}

  private MemberSpace createMemberSpace() {
    String username = "thread-revoke-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, PASSWORD, StudioRole.USER);
    Cookie memberCookie = cookie(accounts.login(username, PASSWORD).token());
    Long administratorId = WebAccountTestFixture.adminUserId(jdbc);
    Long agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            Long.class,
            administratorId);
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, 'thread-race', '{}'::jsonb)",
        ENVIRONMENT_ID,
        administratorId);
    var space = chatSpaces.create(administratorId, "Thread race");
    chatSpaces.putMember(administratorId, space.id(), member.id(), Role.MEMBER);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.ENVIRONMENT, ENVIRONMENT_ID);
    chatSpaceShares.share(administratorId, space.id(), AssetKind.AGENT, agentId);
    when(sessionCwdProbe.probe(EnvironmentId.of(ENVIRONMENT_ID), CWD))
        .thenReturn(new HostStamp(EnvironmentId.of(ENVIRONMENT_ID), UUID.randomUUID()));

    return new MemberSpace(space.id(), member.id(), memberCookie, agentId);
  }

  private JsonNode createSession(Long spaceId, Cookie memberCookie, Long agentId) throws Exception {
    String sessionBody =
        mapper.writeValueAsString(
            Map.of(
                "title", "Thread session",
                "environmentId", ENVIRONMENT_ID,
                "cwd", CWD,
                "workspaceMode", "EXISTING",
                "agentId", agentId));
    return json(
        mvc.perform(
                post("/api/chat-spaces/" + spaceId + "/sessions")
                    .cookie(memberCookie)
                    .header("Origin", ORIGIN)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType("application/json")
                    .content(sessionBody))
            .andExpect(status().isOk())
            .andReturn());
  }

  private Scenario acceptSessionTurn(Long spaceId, Long memberId, Cookie memberCookie, Long agentId)
      throws Exception {
    JsonNode session = createSession(spaceId, memberCookie, agentId);
    Long threadId = Long.valueOf(session.path("threadId").asText());
    Long headEntryId =
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id = ?", Long.class, threadId);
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
    Long controlId = Long.valueOf(turn.path("controlId").asText());
    // The revocation key must be the space through which the HTTP turn was actually accepted.
    assertEquals(
        spaceId,
        jdbc.queryForObject(
            """
            select a.space_id
            from harness_thread_command c
            join harness_control_authorization a on a.control_id = cast(c.payload ->> 'identity' as bigint)
            where c.thread_id = ? and c.kind = 'USER_MESSAGE'
            """,
            Long.class,
            threadId));
    return new Scenario(spaceId, memberId, memberCookie, threadId, controlId, agentId);
  }

  private void assertAcceptedCommand(Long threadId, ThreadState before, UUID idempotencyKey) {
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
            "select kind from harness_thread_command where thread_id = ? and sequence = ?",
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

  private ThreadState awaitRevocationStoppedTurn(
      Long threadId, ThreadState before, long minimumVersionDelta) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    long minimumVersion = before.version() + minimumVersionDelta;
    ThreadState current = threadState(threadId);
    while (System.nanoTime() < deadline) {
      if (current.version() >= minimumVersion
          && current.entryCount() > before.entryCount()
          && !before.headEntryId().equals(current.headEntryId())
          && current.threadWakeVersion() == 0) {
        return current;
      }
      Thread.sleep(20);
      current = threadState(threadId);
    }
    assertTrue(
        current.version() >= minimumVersion,
        "Expected version >= " + minimumVersion + ", observed " + current.version());
    assertRevocationStoppedTurn(before, current);
    return current;
  }

  private static void assertRevocationStoppedTurn(ThreadState before, ThreadState after) {
    assertTrue(after.entryCount() > before.entryCount());
    assertFalse(before.headEntryId().equals(after.headEntryId()));
    assertEquals(0, after.threadWakeVersion());
  }

  private ThreadState threadState(Long threadId) {
    ThreadRow row =
        jdbc.queryForObject(
            "select next_command_sequence, version, head_entry_id from harness_thread where id = ?",
            (result, index) ->
                new ThreadRow(
                    result.getLong("next_command_sequence"),
                    result.getLong("version"),
                    result.getObject("head_entry_id", Long.class)),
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
                             where target_kind = 'THREAD' and target_id = ?), 0)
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
            "select count(*) from space_member where space_id = ? and user_id = ?",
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

  private static String turnPath(Long threadId) {
    return "/api/harness/threads/" + threadId + "/turns";
  }

  private static String memberPath(Long spaceId, Long memberId) {
    return "/api/chat-spaces/" + spaceId + "/members/" + memberId;
  }

  private static String startBody(Long headEntryId, Long agentId) {
    return "{\"expectedHeadEntryId\":\"%s\",\"agentId\":\"%s\",".formatted(headEntryId, agentId)
        + "\"contents\":[{\"type\":\"TEXT\",\"text\":\"Initial turn\"}]}";
  }

  private static String appendBody(Long controlId) {
    return "{\"controlId\":\"%s\",\"contents\":[{\"type\":\"TEXT\",\"text\":\"Concurrent input\"}]}"
        .formatted(controlId);
  }

  private JsonNode json(MvcResult result) throws Exception {
    return mapper.readTree(result.getResponse().getContentAsString());
  }

  private static Cookie cookie(String token) {
    return new Cookie(StudioBrowserSession.COOKIE, token);
  }

  private record Scenario(
      Long spaceId,
      Long memberId,
      Cookie memberCookie,
      Long threadId,
      Long controlId,
      Long agentId) {}

  private record ThreadRow(long nextCommandSequence, long version, Long headEntryId) {}

  private record ThreadState(
      long nextCommandSequence,
      long version,
      Long headEntryId,
      long commandCount,
      long entryCount,
      long threadWakeVersion) {}
}
