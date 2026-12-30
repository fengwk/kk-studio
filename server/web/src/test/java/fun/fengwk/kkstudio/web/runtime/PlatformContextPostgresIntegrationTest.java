package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceBranchCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleDraftDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleRunDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceScheduleTargetDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreatedDTO;
import fun.fengwk.kkstudio.chatspace.dto.ScheduleTriggerDTO;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleRunOutcome;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTargetType;
import fun.fengwk.kkstudio.chatspace.schedule.ScheduleTriggerType;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TempAttachmentDTO;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO.TextDTO;
import fun.fengwk.kkstudio.platform.orchestration.TempRelayAuthorization;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher.Publication;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Binding;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt.Registration;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Platform baselines, native reuse and private SYSTEM content through production paths. */
class PlatformContextPostgresIntegrationTest extends LocalTurnPostgresTestSupport {
  @Test
  void platformBaselineChangesOnlyWhenTheNativeBindingChanges() throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));
    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      var created = createOpening(actor, space, environment, agent, "baseline opening");
      awaitRuntimeEvidence(created.threadId());
      awaitConfirmedExit(latestTurn(created.threadId()));
      assertBaseline(created.threadId(), 1);
      Long reused = submitIdle(created.threadId(), agent, "unaltered user input");
      awaitConfirmedExit(reused);
      assertEquals(NATIVE_SESSION_ID, localClients.plans.get(reused).getNativeSessionId());
      assertBaseline(created.threadId(), 1);
      jdbc.update(
          "update agent set native_agent=?, version=version+1 where id=?",
          "changed-profile",
          agent);
      Long changed = submitIdle(created.threadId(), agent, "after native binding change");
      awaitConfirmedExit(changed);
      assertEquals("", localClients.plans.get(changed).getNativeSessionId());
      assertBaseline(created.threadId(), 2);
      // Host skill metadata can change without changing the Agent version.
      doReturn(
              List.of(
                  new HostAgentContext.Skill(
                      "fixture-skill", "first skill description", "/skills/fixture/SKILL.md")))
          .when(localPreparation)
          .skills(any(), anyString(), any(), eq(false));
      Long skilled = submitIdle(created.threadId(), agent, "host skill added");
      awaitConfirmedExit(skilled);
      assertEquals("", localClients.plans.get(skilled).getNativeSessionId());
      assertTrue(
          localClients
              .plans
              .get(skilled)
              .getAppendSystemPrompt()
              .contains("first skill description"));
      assertBaseline(created.threadId(), 3);
      doReturn(
              List.of(
                  new HostAgentContext.Skill(
                      "fixture-skill", "changed skill description", "/skills/fixture/SKILL.md")))
          .when(localPreparation)
          .skills(any(), anyString(), any(), eq(false));
      Long skillChanged = submitIdle(created.threadId(), agent, "host skill changed");
      awaitConfirmedExit(skillChanged);
      assertEquals("", localClients.plans.get(skillChanged).getNativeSessionId());
      assertBaseline(created.threadId(), 4);
      assertPrivateSections(actor, space, created.sessionId(), created.threadId());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"codebuddy", "devin"})
  void runtimesWithoutAppendSystemKeepUserInputIntact(String runtime) throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
    jdbc.update("update agent set runtime=?, native_agent=null where id=?", runtime, agent);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      var created = createOpening(actor, space, environment, agent, "literal user input");
      awaitRuntimeEvidence(created.threadId());
      Long run = latestTurn(created.threadId());
      awaitConfirmedExit(run);
      var plan = localClients.plans.get(run);
      assertEquals("literal user input", plan.getInput());
      assertEquals("", plan.getAppendSystemPrompt());
      assertPlatformPrompt(plan.getFreshSessionPrefix());
      assertBaseline(created.threadId(), 1);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void localCloudLocalSwitchWritesDriverBaselinesAndHandsOffHistory(boolean compact)
      throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));
    doReturn(
            List.of(
                new HostAgentContext.Skill(
                    "local-private-skill",
                    "private local skill description",
                    "/skills/private/SKILL.md")))
        .when(localPreparation)
        .skills(any(), anyString(), any(), eq(false));
    var cloudRequest = new AgentCreateDTO();
    cloudRequest.setName("cloud-switch");
    cloudRequest.setDriver("builtin");
    cloudRequest.setDefaultModelId(
        jdbc.queryForObject(
            "select id from model where owner_user_id=? limit 1", Long.class, actor));
    cloudRequest.setVariant("default");
    Long cloud = agents.createAgent(actor, cloudRequest).getId();
    jdbc.update(
        "insert into chat_space_agent(space_id,agent_id,shared_by_user_id) values (?,?,?)",
        space,
        cloud,
        actor);
    try (TestDispatcher dispatcher = new TestDispatcher(true)) {
      dispatcher.start();
      var created = createOpening(actor, space, environment, agent, "local before switch");
      awaitRuntimeEvidence(created.threadId());
      awaitConfirmedExit(latestTurn(created.threadId()));
      submitCloud(created.threadId(), cloud, "cloud between switches");
      if (compact) {
        CompactionTestSettings.setKeepRecent(systemSettings);
        for (int i = 0; i < 2; i++) {
          submitCloud(created.threadId(), cloud, ("cloud history " + i + " ").repeat(1600));
        }
        gateway.contextLimitOnce("cloud compaction checkpoint");
        submitCloud(created.threadId(), cloud, "cloud compaction checkpoint");
        assertTrue(
            jdbc.queryForObject(
                    "select count(*) from harness_entry where session_id=? and kind='COMPACTION'",
                    Integer.class,
                    created.sessionId())
                > 0);
      }
      for (String context : gateway.systemInstructions()) {
        assertFalse(context.contains(LOCAL_TRUST_BOUNDARY));
        assertFalse(context.contains("private local skill description"));
        assertFalse(context.contains("/skills/private/SKILL.md"));
      }
      for (String context : gateway.contexts()) {
        assertFalse(context.contains(LOCAL_TRUST_BOUNDARY));
        assertFalse(context.contains("private local skill description"));
        assertFalse(context.contains("/skills/private/SKILL.md"));
      }
      Long returned = submitIdle(created.threadId(), agent, "local after switch");
      awaitConfirmedExit(returned);
      var plan = localClients.plans.get(returned);
      assertEquals("", plan.getNativeSessionId());
      if (!compact) {
        assertTrue(plan.getFreshSessionPrefix().contains("local before switch"));
        assertTrue(plan.getFreshSessionPrefix().contains("local fixture assistant reply"));
        assertTrue(plan.getFreshSessionPrefix().contains("cloud between switches"));
      } else {
        assertTrue(plan.getFreshSessionPrefix().contains("cloud compaction checkpoint"));
      }
      assertTrue(plan.getFreshSessionPrefix().contains("ACK:"));
      assertEquals(
          compact ? 4 : 3,
          jdbc.queryForObject(
              "select count(*) from harness_entry where session_id=? and kind='SYSTEM'",
              Integer.class,
              created.sessionId()));
    }
  }

  @Test
  void newSessionOpeningPersistsProbeEvidenceAndSecondTurnReusesNativeSession() throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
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
      Long previousTurn = latestTurn(created.threadId());
      awaitConfirmedExit(previousTurn);
      var firstPlan = localClients.plans.get(previousTurn);
      assertPlatformPrompt(firstPlan.getAppendSystemPrompt());
      assertEquals("", firstPlan.getFreshSessionPrefix());
      assertFalse(firstPlan.getAppendSystemPrompt().contains("Turn preparation fixture"));

      String input = "second \"turn\" \\ path\nnext line";
      Long secondTurn = submitIdle(created.threadId(), agent, input);
      awaitConfirmedExit(secondTurn);
      assertEquals(
          input,
          jdbc.queryForObject(
              "select e.payload #>> '{message,contents,0,text}' from harness_entry e join harness_thread t on t.session_id=e.session_id where t.id=? and e.payload #>> '{message,role}'='USER' order by e.id desc limit 1",
              String.class,
              created.threadId()));
      var resumed = localClients.plans.get(secondTurn);
      assertEquals(NATIVE_SESSION_ID, resumed.getNativeSessionId());
      assertEquals(firstPlan.getAppendSystemPrompt(), resumed.getAppendSystemPrompt());
      assertTrue(resumed.getFreshSessionPrefix().contains("new session opening"));
      assertEquals(
          NATIVE_SESSION_ID,
          jdbc.queryForObject(
              "select native_session_id from local_thread_binding where thread_id = ?",
              String.class,
              created.threadId()));

      // Mutable display names never change frozen platform sections or the reuse fingerprint.
      spaces.rename(actor, space, 0, "Renamed fixture");
      jdbc.update(
          "insert into plugin_configuration(owner_user_id,plugin_id,config,version) values (?,'minimax-mavis','{}'::json,1)",
          actor);
      jdbc.update(
          "update environment set config=jsonb_set(config,'{mcpServers}','{\"fixture-mcp\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:1/mcp\"}}'::jsonb) where id=?",
          environment);
      Long renamedTurn = submitIdle(created.threadId(), agent, "after rename");
      awaitConfirmedExit(renamedTurn);
      var renamedPlan = localClients.plans.get(renamedTurn);
      assertEquals(NATIVE_SESSION_ID, renamedPlan.getNativeSessionId());
      assertEquals(firstPlan.getAppendSystemPrompt(), renamedPlan.getAppendSystemPrompt());
      assertEquals(
          1,
          jdbc.queryForObject(
              "select count(*) from harness_entry e join harness_thread t on t.session_id=e.session_id where t.id=? and e.kind='SYSTEM'",
              Integer.class,
              created.threadId()));

      assertBaseline(created.threadId(), 1);

      // Override only effort: the settled binding must not be passed to the Daemon.
      Long overrideTurn =
          submitIdle(
              created.threadId(), agent, "new effort", "{\"type\":\"LOCAL\",\"effort\":\"high\"}");
      awaitConfirmedExit(overrideTurn);
      var overriddenPlan = localClients.plans.get(overrideTurn);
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
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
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
      Long sourceTurn = latestTurn(sourceSession.threadId());
      awaitConfirmedExit(sourceTurn);

      Long sourceCut = awaitTurnEnd(sourceSession.threadId());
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
                  List.of(new TextDTO("branch opening")),
                  false));
      assertEquals(
          RUNTIME_VERSION,
          awaitRuntimeEvidence(branch.threadId()),
          "Branch opening must freeze the probed Local runtime version before dispatch");
      Long branchFirstTurn = latestTurn(branch.threadId());
      awaitConfirmedExit(branchFirstTurn);
      assertEquals("", localClients.plans.get(branchFirstTurn).getNativeSessionId());
      // Shared path includes the source baseline; the newest one belongs to the branch.
      var branchPath =
          store.transaction(
              tx ->
                  tx.entries()
                      .loadPath(tx.threads().find(branch.threadId()).orElseThrow().headEntryId()));
      var ownStart =
          branchPath.entries().stream()
              .filter(
                  e ->
                      e.payload() instanceof HistoryStartPayload start
                          && start.ownerThreadId().equals(branch.threadId()))
              .findFirst()
              .orElseThrow();
      assertTrue(
          branchPath.entries().get(branchPath.entries().indexOf(ownStart) - 1).payload()
              instanceof SystemPayload);
      var branchSystem =
          (SystemPayload)
              branchPath.entries().get(branchPath.entries().indexOf(ownStart) - 1).payload();
      String branchPlatform = branchSystem.sections().get("platform");
      assertPlatformPrompt(branchPlatform);
      assertFalse(branchPlatform.contains(branch.threadId().toString()));
      Long sourceFollowup = submitIdle(sourceSession.threadId(), agent, "source after branch");
      awaitConfirmedExit(sourceFollowup);
      assertEquals(NATIVE_SESSION_ID, localClients.plans.get(sourceFollowup).getNativeSessionId());

      var draft =
          new ChatSpaceScheduleDraftDTO(
              "automatic Local run",
              "scheduled opening",
              true,
              new ScheduleTriggerDTO(
                  ScheduleTriggerType.ONCE,
                  null,
                  LocalDate.now().plusDays(1).toString(),
                  "12:00",
                  null,
                  null,
                  null,
                  10),
              "UTC",
              agent,
              new ChatSpaceScheduleTargetDTO(
                  ScheduleTargetType.NEW_SESSION,
                  null,
                  null,
                  environment,
                  "/work",
                  WorkspaceMode.EXISTING));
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
      scheduleDispatcher.dispatch(scheduleDispatcher.claim().orElseThrow());
      ChatSpaceScheduleRunDTO scheduled =
          schedules.runs(actor, space, schedule.id(), null).items().getFirst();
      assertEquals(ScheduleRunOutcome.SUBMITTED, scheduled.result());
      assertTrue(scheduled.outputThreadId() != null);
      Long scheduledThread = scheduled.outputThreadId();
      assertEquals(
          RUNTIME_VERSION,
          awaitRuntimeEvidence(scheduledThread),
          "automatic Schedule opening must freeze the probed Local runtime version before dispatch");
      Long scheduledFirstTurn = latestTurn(scheduledThread);
      awaitConfirmedExit(scheduledFirstTurn);

      Long branchFollowup = submitIdle(branch.threadId(), agent, "branch follow-up");
      awaitConfirmedExit(branchFollowup);
      assertEquals(NATIVE_SESSION_ID, localClients.plans.get(branchFollowup).getNativeSessionId());

      Long scheduledFollowup = submitIdle(scheduledThread, agent, "schedule follow-up");
      awaitConfirmedExit(scheduledFollowup);
      assertEquals(
          NATIVE_SESSION_ID, localClients.plans.get(scheduledFollowup).getNativeSessionId());

      assertEquals(6, localClients.probeCount.get());
      assertFalse(localClients.probedInsideTransaction.get());
    }
  }

  @Test
  void forkedHistoryCannotReuseCreationTempReceiptDuringLocalPreparation() throws Exception {
    Long actor = fixtureActor();
    Long environment = nextId();
    UUID daemonId = UUID.randomUUID();
    UUID generation = UUID.randomUUID();
    Long space = nextId();
    Long agent = createLocalAgent(actor, environment);
    insertFixture(actor, environment, daemonId, nodeInstanceId, generation, space, agent);
    localClients.client = new FakeLocalTurnClient(environment, daemonId, generation, localClients);
    when(daemon.localTurn(environment)).thenReturn(Optional.of(localClients.client));
    stubDirectoryProbe(environment, daemonId);
    when(tempPublisher.publish(any(), anyString(), any(byte[].class)))
        .thenReturn(
            new Publication(UUID.randomUUID(), "history.txt", "/tmp/kkstudio-test-history.txt"));

    UUID creationKey = UUID.randomUUID();
    UUID managedEntryId = UUID.randomUUID();
    Long receiptId =
        tempReceipts.register(
            new Registration(
                new Binding(
                    actor,
                    space,
                    null,
                    null,
                    TempRelayAuthorization.creationKeyHash(actor, space, creationKey),
                    environment,
                    "/work"),
                managedEntryId,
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
                  WorkspaceMode.EXISTING,
                  agent,
                  List.of(new TempAttachmentDTO(receiptId.toString()))));
      awaitRuntimeEvidence(source.threadId());
      Long sourceTurn = latestTurn(source.threadId());
      awaitConfirmedExit(sourceTurn);
      Long sourceCut = awaitTurnEnd(source.threadId());

      var sourcePlan = localClients.plans.get(sourceTurn);
      assertEquals(1, sourcePlan.getTempEntriesCount());
      assertEquals(managedEntryId.toString(), sourcePlan.getTempEntries(0).getEntryId());

      String forkBody =
          "{\"sourceSessionId\":\"%s\",\"sourceThreadId\":\"%s\","
                  .formatted(source.sessionId(), source.threadId())
              + "\"turnEndEntryId\":\"%s\",\"title\":\"Temp fork\",".formatted(sourceCut)
              + "\"environmentId\":\"%s\",\"workspaceMode\":\"EXISTING\",\"cwd\":\"/work\"}"
                  .formatted(environment);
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
      Long forkSession = Long.valueOf(fork.path("sessionId").asString());
      Long forkThread = Long.valueOf(fork.path("threadId").asString());
      assertTrue(
          jdbc.queryForObject(
                  "select count(*) from harness_entry where session_id = ? and payload::text like ?",
                  Integer.class,
                  forkSession,
                  "%" + receiptId + "%")
              > 0,
          "the real Fork must retain the source TEMP history entry");

      assertEquals(
          0,
          jdbc.queryForObject(
              "select count(*) from harness_entry where session_id=? and kind='SYSTEM'",
              Integer.class,
              forkSession));
      Long forkTurn = submitIdle(forkThread, agent, "continue fork");
      awaitConfirmedExit(forkTurn);
      assertBaseline(forkThread, 1);
      var forkPlan = localClients.plans.get(forkTurn);
      assertEquals("", forkPlan.getNativeSessionId());
      assertTrue(
          forkPlan.getHandoffTempEntriesList().stream()
              .noneMatch(entry -> managedEntryId.toString().equals(entry.getEntryId())));
      assertTrue(
          forkPlan
              .getFreshSessionPrefix()
              .contains("[Unavailable attachment: attachment " + receiptId + "]"));
    }
  }
}
