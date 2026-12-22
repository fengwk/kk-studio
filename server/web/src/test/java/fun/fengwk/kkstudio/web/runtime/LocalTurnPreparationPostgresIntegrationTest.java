package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceSchedules;
import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO.Type;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.daemon.localturn.AgentTurnSubscription;
import fun.fengwk.kkstudio.platform.daemon.localturn.EnvironmentLocalTurnClient;
import fun.fengwk.kkstudio.platform.daemon.localturn.LocalTurnRouteIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalLaunchAuthorization;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalRuntimeCapability;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnControl;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnExit;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnHistory;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnPlan;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnState;
import fun.fengwk.kkstudio.platform.daemon.protocol.LocalTurnTerminal;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TempAttachmentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.orchestration.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.orchestration.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.orchestration.TempUploadReceipt.Registration;
import fun.fengwk.kkstudio.platform.orchestration.TempUploadReceiptService;
import fun.fengwk.kkstudio.platform.storage.service.TempCreationBindingHash;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Real PostgreSQL acceptance persists Local probe evidence for each product opening path. */
@Import(LocalTurnPreparationPostgresIntegrationTest.FakeEnvironmentConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class LocalTurnPreparationPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String RUNTIME_VERSION = "fixture-runtime-9.8.7";
  private static final String NATIVE_SESSION_ID = "fixture-native-session";
  private final HttpClient http = HttpClient.newHttpClient();

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper json;

  @Autowired
  @Qualifier("nodeInstanceId")
  private UUID nodeInstanceId;

  @Autowired private HarnessStore store;
  @Autowired private AgentService agents;
  @Autowired private ChatSpaceSessionCreation sessions;
  @Autowired private ChatSpaceSchedules schedules;
  @Autowired private ChatSpaceService spaces;
  @Autowired private StudioAccountService accounts;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private DriverRegistry driverRegistry;
  @Autowired private TempUploadReceiptService tempReceipts;
  @Autowired private FakeEnvironmentLocalTurnClients localClients;
  @MockitoBean private EnvironmentDaemonServer daemon;
  @MockitoBean private ExecutionTempPublisher tempPublisher;

  @DynamicPropertySource
  static void fastWorkPoll(DynamicPropertyRegistry registry) {
    registry.add("kk-studio.harness.dispatcher.poll-interval", () -> "20ms");
  }

  /** A queued production HTTP Local opening survives rejected deletion, then archive revokes it. */
  @Test
  void activeLocalAgentDeletePreservesQueuedHttpOpeningUntilArchive() throws Exception {
    UUID actor = fixtureActor();
    UUID environment = UUID.randomUUID();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);

    String username = "local-archive-member";
    String password = "test-password";
    UUID member = accounts.create(username, password, StudioRole.USER).id();
    spaces.putMember(actor, space, member, Role.MEMBER);
    String cookie = StudioBrowserSession.COOKIE + "=" + accounts.login(username, password).token();
    var openRequest =
        HttpRequest.newBuilder(URI.create(origin() + "/api/chat-spaces/" + space + "/sessions"))
            .header("Origin", origin())
            .header("Cookie", cookie)
            .header("Content-Type", "application/json")
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    json.writeValueAsString(
                        new ChatSpaceSessionCreateDTO(
                            "Local opening",
                            null,
                            environment,
                            "/work",
                            agent,
                            List.of(new TextDTO("queued Local turn"))))))
            .build();
    HttpResponse<String> createdResponse =
        http.send(openRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, createdResponse.statusCode(), createdResponse.body());
    ChatSpaceSessionCreatedDTO created =
        json.readValue(createdResponse.body(), ChatSpaceSessionCreatedDTO.class);
    UUID threadId = created.threadId();
    assertEquals(
        "SHARED",
        jdbc.queryForObject(
            "select (payload #>> '{identity,authorizationSource}')::jsonb #>> '{agent,source}'"
                + " from harness_thread_command where thread_id = ? and kind = 'USER_MESSAGE'",
            String.class,
            threadId));
    assertEquals(
        1,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));

    long agentVersion =
        jdbc.queryForObject("select version from agent where id = ?", Long.class, agent);
    var deleteRequest =
        HttpRequest.newBuilder(
                URI.create(
                    origin()
                        + "/api/platform/agents/"
                        + agent
                        + "?expectedVersion="
                        + agentVersion))
            .header("Origin", origin())
            .header("Cookie", adminCookieHeader())
            .DELETE()
            .build();
    HttpResponse<String> deleteResponse =
        http.send(deleteRequest, HttpResponse.BodyHandlers.ofString());
    assertEquals(204, deleteResponse.statusCode(), deleteResponse.body());
    awaitThreadWorkCleared(threadId);
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from chat_space_agent where agent_id = ?", Integer.class, agent));
  }

  @Test
  void newSessionOpeningPersistsProbeEvidenceAndSecondTurnReusesNativeSession() throws Exception {
    UUID actor = fixtureActor();
    UUID environment = UUID.randomUUID();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));

    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      var created = createOpening(actor, space, environment, agent, "new session opening");
      awaitRuntimeEvidence(created.threadId());
      UUID previousTurn = latestTurn(created.threadId());
      awaitConfirmedExit(previousTurn);
      var firstPlan = localClients.plans.get(previousTurn.toString());
      assertTrue(
          firstPlan.getAppendSystemPrompt().contains("You are working in a shared ChatSpace"));
      assertEquals("", firstPlan.getFreshSessionPrefix());
      assertFalse(firstPlan.getAppendSystemPrompt().contains("Turn preparation fixture"));

      UUID secondTurn = submitIdle(created.threadId(), agent, "second turn");
      awaitConfirmedExit(secondTurn);
      var resumed = localClients.plans.get(secondTurn.toString());
      assertEquals(NATIVE_SESSION_ID, resumed.getNativeSessionId());
      assertEquals(firstPlan.getAppendSystemPrompt(), resumed.getAppendSystemPrompt());
      assertTrue(resumed.getFreshSessionPrefix().contains("new session opening"));
      assertEquals(
          NATIVE_SESSION_ID,
          jdbc.queryForObject(
              "select native_session_id from local_turn_execution where id = ?",
              String.class,
              previousTurn));

      // Mutable display names never change frozen platform sections or the reuse fingerprint.
      spaces.rename(actor, space, 0, "Renamed fixture");
      UUID renamedTurn = submitIdle(created.threadId(), agent, "after rename");
      awaitConfirmedExit(renamedTurn);
      var renamedPlan = localClients.plans.get(renamedTurn.toString());
      assertEquals(NATIVE_SESSION_ID, renamedPlan.getNativeSessionId());
      assertEquals(firstPlan.getAppendSystemPrompt(), renamedPlan.getAppendSystemPrompt());
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_entry e join harness_thread t on t.session_id=e.session_id where t.id=? and e.kind='SYSTEM'",
              Integer.class,
              created.threadId()));

      // Override only effort: the settled binding must not be passed to the Daemon.
      UUID overrideTurn =
          submitIdle(
              created.threadId(), agent, "new effort", "{\"type\":\"LOCAL\",\"effort\":\"high\"}");
      awaitConfirmedExit(overrideTurn);
      var overriddenPlan = localClients.plans.get(overrideTurn.toString());
      assertEquals("high", overriddenPlan.getEffort());
      assertEquals("", overriddenPlan.getNativeSessionId());
      assertEquals(
          2,
          jdbc.queryForObject(
              "select count(*) from harness_entry e join harness_thread t on t.session_id=e.session_id where t.id=? and e.kind='SYSTEM'",
              Integer.class,
              created.threadId()));
      assertEquals(4, localClients.probeCount.get());
      assertFalse(localClients.probedInsideTransaction.get());
    }
  }

  @Test
  void branchAndClaimedAutomaticScheduleOpenWithPersistedProbeEvidence() throws Exception {
    UUID actor = fixtureActor();
    UUID environment = UUID.randomUUID();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));

    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      ChatSpaceSessionCreatedDTO sourceSession =
          createOpening(actor, space, environment, agent, "completed Local source");
      awaitRuntimeEvidence(sourceSession.threadId());
      UUID sourceTurn = latestTurn(sourceSession.threadId());
      awaitConfirmedExit(sourceTurn);

      UUID sourceCut = awaitTurnEnd(sourceSession.threadId());
      TurnReceipt branch =
          sessions.branch(
              actor,
              space,
              sourceSession.threadId(),
              UUID.randomUUID(),
              new ChatSpaceBranchCreateDTO(
                  "branch opening",
                  null,
                  sourceCut,
                  agent,
                  List.of(new TextDTO("branch opening"))));
      assertEquals(
          RUNTIME_VERSION,
          awaitRuntimeEvidence(branch.threadId()),
          "Branch opening must freeze the probed Local runtime version before dispatch");
      UUID branchFirstTurn = latestTurn(branch.threadId());
      awaitConfirmedExit(branchFirstTurn);

      var draft =
          new ChatSpaceScheduleDraftDTO(
              "automatic Local run",
              "scheduled opening",
              true,
              new ScheduleTriggerDTO(
                  ScheduleTriggerDTO.Type.ONCE,
                  null,
                  LocalDate.now().plusDays(1).toString(),
                  "12:00",
                  null,
                  null,
                  null,
                  10),
              "UTC",
              agent,
              new ChatSpaceScheduleTargetDTO(Type.NEW_SESSION, null, null, environment, "/work"));
      var schedule = schedules.create(actor, space, UUID.randomUUID(), draft);
      Instant dueAt = Instant.now().truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(1));
      LocalDateTime scheduledLocal = LocalDateTime.ofInstant(dueAt, ZoneOffset.UTC);
      jdbc.update(
          "update chat_space_schedule set updated_at = current_timestamp, trigger = jsonb_set(jsonb_set(trigger, '{localDate}', to_jsonb(?::text)), '{time}', to_jsonb(?::text)) where id = ?",
          scheduledLocal.toLocalDate().toString(),
          scheduledLocal.toLocalTime().toString().substring(0, 5),
          schedule.id());
      jdbc.update(
          "update durable_work set available_at = ? where target_kind = 'SCHEDULE' and target_id = ?",
          OffsetDateTime.ofInstant(dueAt, ZoneOffset.UTC),
          schedule.id());
      schedules.dispatch(schedules.claim().orElseThrow());
      ChatSpaceScheduleRunDTO scheduled =
          schedules.runs(actor, space, schedule.id(), null).items().getFirst();
      assertEquals(ChatSpaceScheduleRunDTO.Result.SUBMITTED, scheduled.result());
      assertTrue(scheduled.outputThreadId() != null);
      UUID scheduledThread = scheduled.outputThreadId();
      assertEquals(
          RUNTIME_VERSION,
          awaitRuntimeEvidence(scheduledThread),
          "automatic Schedule opening must freeze the probed Local runtime version before dispatch");
      UUID scheduledFirstTurn = latestTurn(scheduledThread);
      awaitConfirmedExit(scheduledFirstTurn);

      UUID branchFollowup = submitIdle(branch.threadId(), agent, "branch follow-up");
      awaitConfirmedExit(branchFollowup);
      assertEquals(
          NATIVE_SESSION_ID,
          localClients.plans.get(branchFollowup.toString()).getNativeSessionId());

      UUID scheduledFollowup = submitIdle(scheduledThread, agent, "schedule follow-up");
      awaitConfirmedExit(scheduledFollowup);
      assertEquals(
          NATIVE_SESSION_ID,
          localClients.plans.get(scheduledFollowup.toString()).getNativeSessionId());

      assertEquals(5, localClients.probeCount.get());
      assertFalse(localClients.probedInsideTransaction.get());
    }
  }

  @Test
  void forkedHistoryCannotReuseCreationTempReceiptDuringLocalPreparation() throws Exception {
    UUID actor = fixtureActor();
    UUID environment = UUID.randomUUID();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    UUID space = UUID.randomUUID();
    UUID agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));

    UUID creationKey = UUID.randomUUID();
    UUID receiptId = UUID.randomUUID();
    tempReceipts.register(
        new Registration(
            new Binding(
                actor,
                space,
                null,
                TempCreationBindingHash.sha256(actor, space, creationKey),
                environment,
                "/work"),
            receiptId,
            "notes.txt",
            "text/plain",
            14,
            "a".repeat(64),
            Instant.now().plus(Duration.ofHours(1))));

    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      var source =
          sessions.create(
              actor,
              space,
              creationKey,
              new ChatSpaceSessionCreateDTO(
                  "Temp source",
                  null,
                  environment,
                  "/work",
                  agent,
                  List.of(new TempAttachmentDTO(receiptId.toString()))));
      awaitRuntimeEvidence(source.threadId());
      UUID sourceTurn = latestTurn(source.threadId());
      awaitConfirmedExit(sourceTurn);
      UUID sourceCut = awaitTurnEnd(source.threadId());

      var sourcePlan = localClients.plans.get(sourceTurn.toString());
      assertEquals(1, sourcePlan.getTempEntriesCount());
      assertEquals(receiptId.toString(), sourcePlan.getTempEntries(0).getEntryId());

      String forkBody =
          "{\"sourceSessionId\":\"%s\",\"sourceThreadId\":\"%s\","
                  .formatted(source.sessionId(), source.threadId())
              + "\"turnEndEntryId\":\"%s\",\"title\":\"Temp fork\",".formatted(sourceCut)
              + "\"environmentId\":\"%s\",\"cwd\":\"/work\"}".formatted(environment);
      var forkResponse =
          http.send(
              HttpRequest.newBuilder(URI.create(origin() + "/api/chat-spaces/" + space + "/forks"))
                  .header("Origin", origin())
                  .header("Cookie", adminCookieHeader())
                  .header("Idempotency-Key", UUID.randomUUID().toString())
                  .header("Content-Type", "application/json")
                  .POST(HttpRequest.BodyPublishers.ofString(forkBody))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(200, forkResponse.statusCode(), forkResponse.body());
      var fork = json.readTree(forkResponse.body());
      UUID forkSession = UUID.fromString(fork.path("sessionId").asString());
      UUID forkThread = UUID.fromString(fork.path("threadId").asString());
      assertTrue(
          jdbc.queryForObject(
                  "select count(*) from harness_entry where session_id = ? and payload::text like ?",
                  Integer.class,
                  forkSession,
                  "%" + receiptId + "%")
              > 0,
          "the real Fork must retain the source TEMP history entry");

      UUID forkTurn = submitIdle(forkThread, agent, "continue fork");
      awaitConfirmedExit(forkTurn);
      var forkPlan = localClients.plans.get(forkTurn.toString());
      assertTrue(
          forkPlan.getHandoffTempEntriesList().stream()
              .noneMatch(entry -> receiptId.toString().equals(entry.getEntryId())));
      assertTrue(
          (forkPlan.getFreshSessionPrefix() + forkPlan.getFreshSessionPrefix())
              .contains("[Unavailable attachment: attachment " + receiptId + "]"));
    }
  }

  private UUID submitIdle(UUID threadId, UUID agent, String text) throws Exception {
    return submitIdle(threadId, agent, text, "null");
  }

  private UUID submitIdle(UUID threadId, UUID agent, String text, String override)
      throws Exception {
    UUID currentHead =
        jdbc.queryForObject(
            "select head_entry_id from harness_thread where id = ?", UUID.class, threadId);
    var response =
        http.send(
            HttpRequest.newBuilder(
                    URI.create(origin() + "/api/harness/threads/" + threadId + "/turns"))
                .header("Origin", origin())
                .header("Cookie", adminCookieHeader())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"expectedHeadEntryId\":\"%s\",\"agentId\":\"%s\",\"modelOverride\":%s,\"contents\":[{\"type\":\"TEXT\",\"text\":\"%s\"}]}"
                            .formatted(currentHead, agent, override, text)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    UUID executionId = UUID.fromString(json.readTree(response.body()).path("turnId").asString());
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      UUID runId =
          jdbc.query(
              "select l.id from local_turn_execution l join harness_entry e on e.id = l.turn_start_entry_id"
                  + " where l.thread_id = ? and e.payload #>> '{identity,turnId}' = ?",
              result -> result.next() ? result.getObject(1, UUID.class) : null,
              threadId,
              executionId.toString());
      if (runId != null) {
        assertFalse(executionId.equals(runId));
        return runId;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local execution did not allocate a run: " + executionId);
  }

  private UUID fixtureActor() {
    return jdbc.queryForObject(
        "select id from studio_user where username = ?",
        UUID.class,
        WebAccountTestFixture.ADMIN_USERNAME);
  }

  private ChatSpaceSessionCreatedDTO createOpening(
      UUID actor, UUID space, UUID environment, UUID agent, String text) {
    return sessions.create(
        actor,
        space,
        UUID.randomUUID(),
        new ChatSpaceSessionCreateDTO(
            "opening", null, environment, "/work", agent, List.of(new TextDTO(text))));
  }

  private UUID latestTurn(UUID threadId) {
    return jdbc.queryForObject(
        "select id from local_turn_execution where thread_id = ? order by created_at desc limit 1",
        UUID.class,
        threadId);
  }

  private void awaitThreadWorkCleared(UUID threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      Integer workCount =
          jdbc.queryForObject(
              "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
              Integer.class,
              threadId);
      if (workCount != null && workCount == 0) {
        return;
      }
      Thread.sleep(25);
    }
    assertEquals(
        0,
        jdbc.queryForObject(
            "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
            Integer.class,
            threadId));
  }

  private UUID awaitTurnEnd(UUID threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      UUID turnEnd =
          jdbc.query(
              "select turn_end_entry_id from local_turn_execution where thread_id = ? and turn_end_entry_id is not null order by created_at desc limit 1",
              result -> result.next() ? result.getObject(1, UUID.class) : null,
              threadId);
      if (turnEnd != null) {
        return turnEnd;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local turn did not reach its durable end for thread " + threadId);
  }

  private void awaitConfirmedExit(UUID turnId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      String state =
          jdbc.query(
              "select status from harness_execution_exit where turn_start_entry_id = (select turn_start_entry_id from local_turn_execution where id = ?)",
              result -> result.next() ? result.getString(1) : null,
              turnId);
      if ("REMOTE_ACKNOWLEDGED".equals(state)) {
        return;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Local turn exit was not confirmed by the host: " + turnId);
  }

  private String origin() {
    return "http://127.0.0.1:" + port;
  }

  private String awaitRuntimeEvidence(UUID threadId) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (System.nanoTime() < deadline) {
      String parameters =
          jdbc.query(
              "select e.payload #>> '{identity,agent,effectiveParameters}' from local_turn_execution l join harness_entry e on e.id = l.turn_start_entry_id where l.thread_id = ? order by e.sequence desc limit 1",
              result -> result.next() ? result.getString(1) : null,
              threadId);
      if (parameters != null) {
        var json = HarnessJson.STRICT_DECIMAL.readTree(parameters);
        assertEquals(RUNTIME_VERSION, json.path("localRuntimeVersion").asString());
        var capabilities = json.path("localRuntimeCapabilities");
        assertTrue(capabilities.path("answer").asBoolean());
        assertTrue(capabilities.path("compact").asBoolean());
        assertTrue(capabilities.path("nativeAgent").asBoolean());
        assertEquals("steer", capabilities.path("steer").asString());
        return json.path("localRuntimeVersion").asString();
      }
      Thread.sleep(25);
    }
    throw new AssertionError(
        "TURN_START with Local probe evidence was not persisted for thread " + threadId);
  }

  private UUID createLocalAgent(UUID owner, UUID environment) {
    jdbc.update(
        "insert into environment(id,owner_user_id,name,registration_token_hash,config) values (?,?,'Local preparation fixture',repeat('a',64),'{}'::jsonb)",
        environment,
        owner);
    var request = new AgentCreateDTO();
    request.setEnvironmentId(environment);
    request.setName("turn-preparation-local-fixture");
    request.setDriver("local");
    request.setRuntime("claude");
    request.setNativeAgent("fixture-profile");
    request.setTools(List.of());
    request.setSkills(List.of());
    request.setLaunchArgs(List.of());
    return agents.createAgent(owner, request).getId();
  }

  private void insertFixture(
      UUID actor,
      UUID environment,
      UUID daemon,
      UUID node,
      UUID generation,
      UUID space,
      UUID agent) {
    jdbc.update(
        "insert into environment_connection(environment_id,cluster_node_id,lease_token,daemon_instance_id,route_generation,daemon_public_key,status,ready_metadata,last_seen_at,lease_until) values (?, ?, gen_random_uuid(), ?, ?, decode(repeat('01',32),'hex'), 'READY', '{\"daemonVersion\":\"fixture-daemon\",\"hostInfo\":{\"operatingSystem\":\"linux\",\"timeZone\":\"UTC\",\"userName\":\"fixture\",\"homeDirectory\":\"/srv/fixture-home\",\"tempDirectory\":\"/tmp\",\"architecture\":\"amd64\"}}'::jsonb, statement_timestamp(), statement_timestamp() + interval '1 hour')",
        environment,
        node,
        daemon,
        generation);
    jdbc.update("insert into chat_space(id,title) values (?, 'Turn preparation fixture')", space);
    jdbc.update(
        "insert into chat_space_member(space_id,user_id,role) values (?,?,'OWNER')", space, actor);
    jdbc.update(
        "insert into chat_space_environment(space_id,environment_id,shared_by_user_id) values (?,?,?)",
        space,
        environment,
        actor);
    jdbc.update(
        "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (?,?,?)",
        space,
        agent,
        actor);
  }

  // The host owner answers every directory probe (session creation, Fork, turn) for /work.
  private void stubDirectoryProbe(UUID environment, UUID daemonId) {
    when(daemon.invokeOnReadyInstance(
            eq(EnvironmentId.of(environment)), eq(daemonId), any(), any()))
        .thenAnswer(
            invocation -> {
              EnvironmentCapabilityExecutionRequest request = invocation.getArgument(2);
              EnvironmentCapabilityExecutionListener listener = invocation.getArgument(3);
              assertEquals(EnvironmentCapabilityIds.FS_READ, request.descriptor().id());
              listener.onComplete(
                  new EnvironmentCapabilityResult(
                      request.call().id(),
                      List.of(
                          new TextResultContent(
                              "path: /work\nkind: directory\n\n[Showing 0 entries of 0.]")),
                      false,
                      "{\"kind\":\"directory\"}"));
              return mock(EnvironmentCapabilityExecutionHandle.class);
            });
  }

  @TestConfiguration
  static class FakeEnvironmentConfiguration {
    @Bean
    @Primary
    FakeEnvironmentLocalTurnClients localTurnClients() {
      return new FakeEnvironmentLocalTurnClients();
    }
  }

  static final class FakeEnvironmentLocalTurnClients {
    private final AtomicInteger probeCount = new AtomicInteger();
    private final AtomicBoolean probedInsideTransaction = new AtomicBoolean();
    private final Map<String, LocalTurnPlan> plans = new ConcurrentHashMap<>();
    private final Map<String, StartedTurn> started = new ConcurrentHashMap<>();
    private volatile FakeLocalTurnClient client;
  }

  private record StartedTurn(String executionId, String epoch, LocalTurnPlan plan) {}

  private static final class FakeLocalTurnClient implements EnvironmentLocalTurnClient {
    private final LocalTurnRouteIdentity route;
    private final FakeEnvironmentLocalTurnClients owner;

    private FakeLocalTurnClient(
        UUID environment, UUID daemon, UUID generation, FakeEnvironmentLocalTurnClients owner) {
      route = new LocalTurnRouteIdentity(environment, daemon.toString(), generation);
      this.owner = owner;
    }

    @Override
    public LocalTurnRouteIdentity routeIdentity() {
      return route;
    }

    @Override
    public CompletableFuture<LocalTurnResult> exchange(LocalTurnControl control, Duration timeout) {
      if (control.hasProbe()) {
        assertEquals(List.of("claude"), control.getProbe().getRuntimesList());
        owner.probeCount.incrementAndGet();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
          owner.probedInsideTransaction.set(true);
        }
        var capability =
            LocalRuntimeCapability.newBuilder()
                .setRuntime("claude")
                .setInstalled(true)
                .setSupported(true)
                .setVersion(RUNTIME_VERSION)
                .setAnswer(true)
                .setCompact(true)
                .setNativeAgent(true)
                .setSteer("steer")
                .build();
        return CompletableFuture.completedFuture(
            reply(control).addCapabilities(capability).build());
      }
      if (control.hasAttach()) {
        String executionId = control.getAttach().getAuthorization().getExecutionId();
        StartedTurn turn = owner.started.get(control.getRunId());
        var result = reply(control).setExecutionId(executionId);
        if (turn == null) {
          result
              .setState(LocalTurnState.LOCAL_TURN_NOT_STARTED)
              .setHistory(LocalTurnHistory.LOCAL_HISTORY_UNAVAILABLE);
        } else {
          assertEquals(turn.executionId(), executionId);
          result
              .setState(LocalTurnState.LOCAL_TURN_RUNNING)
              .setHistory(LocalTurnHistory.LOCAL_HISTORY_COMPLETE)
              .setStreamEpoch(turn.epoch())
              .setLastCursor(3);
        }
        return CompletableFuture.completedFuture(result.build());
      }
      if (control.hasStart()) {
        LocalLaunchAuthorization authorization = control.getStart().getAuthorization();
        LocalTurnPlan plan = control.getStart().getPlan();
        assertEquals(route.daemonInstanceId(), authorization.getDaemonInstanceId());
        assertEquals(route.routeGeneration().toString(), authorization.getRouteGeneration());
        owner.plans.put(control.getRunId(), plan);
        String epoch = "fixture-epoch-" + control.getRunId();
        owner.started.put(
            control.getRunId(), new StartedTurn(authorization.getExecutionId(), epoch, plan));
        return CompletableFuture.completedFuture(
            reply(control)
                .setExecutionId(authorization.getExecutionId())
                .setState(LocalTurnState.LOCAL_TURN_ACCEPTED)
                .build());
      }
      return CompletableFuture.failedFuture(
          new AssertionError("Unexpected Local turn control action: " + control.getActionCase()));
    }

    private static LocalTurnResult.Builder reply(LocalTurnControl control) {
      return LocalTurnResult.newBuilder()
          .setRunId(control.getRunId())
          .setRequestId(control.getRequestId());
    }

    @Override
    public AgentTurnSubscription subscribe(AgentTurnOpen open) throws IOException {
      StartedTurn turn = owner.started.get(open.getRunId());
      if (turn == null || !turn.epoch().equals(open.getStreamEpoch())) {
        throw new IOException("AgentTurn opened an unknown fixture epoch");
      }
      List<AgentTurnEvent> events =
          List.of(
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(1)
                  .setRuntimeEventJson(
                      "{\"type\":\"session\",\"streamEpoch\":\""
                          + turn.epoch()
                          + "\",\"seq\":1,\"nativeSessionId\":\""
                          + NATIVE_SESSION_ID
                          + "\",\"capabilities\":{\"answer\":true,\"steer\":true,\"compact\":true,\"stopJob\":true}}")
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(2)
                  .setTerminal(
                      LocalTurnTerminal.newBuilder()
                          .setEventJson(
                              "{\"type\":\"ended\",\"streamEpoch\":\""
                                  + turn.epoch()
                                  + "\",\"seq\":2,\"outcome\":{\"kind\":\"completed\"}}"))
                  .build(),
              AgentTurnEvent.newBuilder()
                  .setRunId(open.getRunId())
                  .setStreamEpoch(turn.epoch())
                  .setCursor(3)
                  .setExit(LocalTurnExit.newBuilder().setConfirmed(true))
                  .build());
      return new AgentTurnSubscription() {
        private int index;
        private long acknowledged = open.getCommittedCursor();

        @Override
        public AgentTurnEvent readEvent() {
          return events.get(index++);
        }

        @Override
        public void acknowledge(long cursor) {
          acknowledged = cursor;
        }

        @Override
        public void finish() {}

        @Override
        public void close() {}
      };
    }
  }

  private final class TestDispatcher implements AutoCloseable {
    private final UUID node = nodeInstanceId;
    private final HarnessWorkDispatcher dispatcher;
    private final ExecutorService drain =
        Executors.newSingleThreadExecutor(threads("local-prep-drain-"));
    private final ExecutorService workers =
        Executors.newFixedThreadPool(2, threads("local-prep-worker-"));
    private final ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("local-prep-poll-"));

    private TestDispatcher(boolean includeDriverWorkers) {
      var config =
          new HarnessWorkDispatcherConfig(
              Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(20), 16);
      Map<WorkTargetType, Consumer<ClaimedWork>> handlers = new HashMap<>();
      if (includeDriverWorkers) {
        handlers.putAll(driverRegistry.workHandlers());
      }
      handlers.put(WorkTargetType.THREAD, threadProcessor::process);
      handlers.put(WorkTargetType.TOOL, toolProcessor::process);
      handlers.put(BuiltinWorkType.MODEL, modelProcessor::process);
      dispatcher = new HarnessWorkDispatcher(node, store, config, drain, workers, poll, handlers);
    }

    private void start() {
      dispatcher.start();
    }

    @Override
    public void close() {
      dispatcher.stop();
      drain.shutdownNow();
      workers.shutdownNow();
      poll.shutdownNow();
    }
  }

  private static ThreadFactory threads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return runnable -> {
      Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }
}
