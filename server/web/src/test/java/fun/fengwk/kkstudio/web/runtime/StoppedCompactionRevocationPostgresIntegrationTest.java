package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.dto.StudioRole;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.RuntimeProbe;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Role;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Purpose;
import fun.fengwk.kkstudio.platform.harness.task.TurnPreparation.Selection;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Production admission regressions for manual compaction and STOPPED compaction revocation. */
@Import({
  StoppedCompactionRevocationPostgresIntegrationTest.GatewayConfiguration.class,
  StoppedCompactionRevocationPostgresIntegrationTest.CapabilityConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class StoppedCompactionRevocationPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final long AWAIT_SECONDS = 60;
  private static final long PHASE_B_AWAIT_SECONDS = 5;

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private StudioAccountService accounts;
  @Autowired private HarnessStore store;
  @Autowired private HarnessRuntime runtime;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private SystemSettingsService settings;
  @MockitoSpyBean private TurnPreparation turnPreparation;
  @Autowired private EnvironmentHostQueries hostQueries;

  private static final AtomicInteger HOST_CAPABILITY_CALLS = new AtomicInteger();
  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID actorId;
  private UUID agentId;
  private UUID environmentId;
  private HarnessWorkDispatcher dispatcher;
  private final List<ExecutorService> executors = new ArrayList<>();
  private List<ExecutorService> dispatcherExecutors = List.of();

  @BeforeEach
  void setUp() {
    HOST_CAPABILITY_CALLS.set(0);
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    new HostStamp(
                        invocation.getArgument(0),
                        UUID.fromString("00000000-0000-4000-8000-000000000001"))));
    when(hostQueries.directory(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              HOST_CAPABILITY_CALLS.incrementAndGet();
              return true;
            });
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenAnswer(
            invocation -> {
              HOST_CAPABILITY_CALLS.incrementAndGet();
              return HostAgentContext.EMPTY;
            });
    when(hostQueries.runtime(any(), any()))
        .thenAnswer(
            invocation -> {
              HOST_CAPABILITY_CALLS.incrementAndGet();
              return new RuntimeProbe.Unsupported();
            });
    CompactionTestSettings.setKeepRecent(settings);
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    actorId = WebAccountTestFixture.adminUserId(jdbc);
    actorCookie =
        new Cookie(
            "studio_session",
            accounts
                .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
                .token());
    agentId =
        jdbc.queryForObject(
            "select id from agent where owner_user_id = ? and name = 'default-assistant'",
            UUID.class,
            actorId);
    environmentId = UUID.randomUUID();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        actorId,
        "stop-revoke-" + environmentId);
  }

  @AfterEach
  void stopDispatcher() throws InterruptedException {
    if (dispatcher != null) {
      dispatcher.stop();
    }
    for (ExecutorService executor : executors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : executors) {
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    }
  }

  // An admitted stopped compaction is revoked before its deferred processor can resume.
  @Test
  void revocationUsesOpenStoppedCompactionIdentityFromProductionAdmission() throws Exception {
    var space = chatSpaces.create(actorId, "stopped compaction revocation " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    String username = "compact-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, WebAccountTestFixture.ADMIN_PASSWORD, StudioRole.USER);
    var memberCookie =
        new Cookie(
            "studio_session",
            accounts.login(username, WebAccountTestFixture.ADMIN_PASSWORD).token());
    chatSpaces.putMember(actorId, space.id(), member.id(), Role.MEMBER);
    var session =
        sessionCreation.create(
            actorId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "stopped compaction",
                null,
                environmentId,
                "/workspace",
                WorkspaceMode.EXISTING,
                agentId,
                null));
    UUID threadId = session.threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 1, "first production turn");
    UUID staleHead = threadHead(threadId);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 2, "second production turn");
    stopDispatcherAndAwaitWork(threadId);

    runtime.stopRoot(threadId);
    assertEquals(ThreadExecutionControl.STOPPED, threadStateControl(threadId));

    UUID expectedHeadEntryId = threadHead(threadId);
    var beforeRejection = persistedFacts(threadId);
    mvc.perform(
            get("/api/harness/threads/{threadId}/compaction-availability", threadId)
                .cookie(memberCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(false))
        .andExpect(jsonPath("$.disabledReason").value("EXECUTION_FORBIDDEN"));
    mvc.perform(compact(threadId, expectedHeadEntryId, memberCookie))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.reason").value("RESOURCE_NOT_FOUND"));
    assertEquals(expectedHeadEntryId, threadHead(threadId));
    assertEquals(beforeRejection, persistedFacts(threadId));

    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    mvc.perform(
            get("/api/harness/threads/{threadId}/compaction-availability", threadId)
                .cookie(memberCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(true));
    mvc.perform(compact(threadId, staleHead, memberCookie))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("TURN_HEAD_CHANGED"));
    assertEquals(expectedHeadEntryId, threadHead(threadId));
    assertEquals(beforeRejection, persistedFacts(threadId));

    CountDownLatch compactionClaimed = new CountDownLatch(1);
    CountDownLatch allowThreadProcessor = new CountDownLatch(1);
    try {
      startDispatcher(
          target -> {
            compactionClaimed.countDown();
            try {
              if (!allowThreadProcessor.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("timed out waiting to release the claimed compaction");
              }
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return;
            }
            threadProcessor.process(target);
          });
      var receipt =
          mvc.perform(compact(threadId, expectedHeadEntryId, memberCookie))
              .andExpect(
                  result ->
                      assertEquals(
                          202,
                          result.getResponse().getStatus(),
                          result.getResponse().getContentAsString()))
              .andReturn();

      assertTrue(compactionClaimed.await(AWAIT_SECONDS, TimeUnit.SECONDS));
      TurnStartPayload compactionStart = openCompactionStart(threadId);
      assertTrue(
          compactionStart.identity() != null, "HTTP-admitted maintenance turn freezes identity");
      assertEquals(TurnStartReason.COMPACTION, compactionStart.reason());
      assertEquals(expectedHeadEntryId, compactionStart.identity().acceptedHeadEntryId());
      assertEquals(member.id(), compactionStart.identity().actorId());
      var body = mapper.readTree(receipt.getResponse().getContentAsString());
      assertEquals(compactionStart.identity().turnId().toString(), body.path("turnId").asText());
      assertEquals(threadHead(threadId).toString(), body.path("turnStartEntryId").asText());
      assertEquals(
          compactionStart.compaction().childThreadId().toString(),
          body.path("childThreadId").asText());

      chatSpaces.removeMember(actorId, space.id(), member.id());
      await(
          () ->
              compactionEnd(threadId)
                      .filter(end -> end.outcome() == TurnEndOutcome.STOPPED)
                      .filter(end -> end.reason() == TurnEndReason.ACCESS_REVOKED)
                      .isPresent()
                  && threadStateControl(threadId) == ThreadExecutionControl.STOPPED,
          "membership revocation to stop the compaction");

      TurnEndPayload revokedEnd = compactionEnd(threadId).orElseThrow();
      assertEquals(TurnEndOutcome.STOPPED, revokedEnd.outcome());
      assertEquals(TurnEndReason.ACCESS_REVOKED, revokedEnd.reason());
      assertEquals(ThreadExecutionControl.STOPPED, threadStateControl(threadId));
    } finally {
      allowThreadProcessor.countDown();
    }
  }

  @Test
  void manualCompactionRunsBuiltinSummaryWithRequestActorAndNoParentHostIo() throws Exception {
    var space = chatSpaces.create(actorId, "manual compaction " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    String username = "manual-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, WebAccountTestFixture.ADMIN_PASSWORD, StudioRole.USER);
    var memberCookie =
        new Cookie(
            "studio_session",
            accounts.login(username, WebAccountTestFixture.ADMIN_PASSWORD).token());
    chatSpaces.putMember(actorId, space.id(), member.id(), Role.MEMBER);
    UUID threadId =
        sessionCreation
            .create(
                actorId,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "manual compaction",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    agentId,
                    null))
            .threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 1, "first manual source turn");
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 2, "second manual source turn");
    stopDispatcherAndAwaitWork(threadId);

    UUID expectedHead = threadHead(threadId);
    HOST_CAPABILITY_CALLS.set(0);
    var accepted =
        mvc.perform(compact(threadId, expectedHead, memberCookie))
            .andExpect(status().isAccepted())
            .andReturn();
    TurnStartPayload parentStart = openCompactionStart(threadId);
    assertEquals(TurnStartReason.COMPACTION, parentStart.reason());
    assertEquals(member.id(), parentStart.identity().actorId());
    assertEquals(agentId, parentStart.identity().agent().agentId());
    assertEquals(actorId, parentStart.identity().agent().ownerId());
    assertEquals(expectedHead, parentStart.identity().acceptedHeadEntryId());
    assertEquals(0, HOST_CAPABILITY_CALLS.get(), "COMPACTION preparation must not call the host");
    var receipt = mapper.readTree(accepted.getResponse().getContentAsString());
    assertEquals(parentStart.identity().turnId().toString(), receipt.path("turnId").asText());
    assertEquals(
        parentStart.compaction().childThreadId().toString(),
        receipt.path("childThreadId").asText());

    var beforeActiveRejection = persistedFacts(threadId);
    mvc.perform(
            post("/api/harness/threads/{threadId}/compact", threadId)
                .cookie(memberCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(Map.of("turnId", parentStart.identity().turnId()))))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.reason").value("MANUAL_COMPACTION_UNAVAILABLE"));
    assertEquals(beforeActiveRejection, persistedFacts(threadId));

    startDispatcher(null);
    await(() -> compactionEnd(threadId).isPresent(), "manual summary child settlement");
    TurnEndPayload parentEnd = compactionEnd(threadId).orElseThrow();
    assertEquals(TurnEndOutcome.COMPLETED, parentEnd.outcome());
    assertEquals(0, HOST_CAPABILITY_CALLS.get(), "Builtin compaction must not perform host I/O");
    assertTrue(
        store.<Boolean>readSnapshot(
            tx ->
                tx
                    .entries()
                    .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                    .entries()
                    .stream()
                    .anyMatch(entry -> entry.payload() instanceof CompactionPayload)));
    UUID childId = parentStart.compaction().childThreadId();
    assertTrue(completedBranchInput(childId));
  }

  @Test
  void idleManualCompactionUsesBranchModelOverrideWhenDefaultModelIsTooSmall() throws Exception {
    UUID defaultModelId =
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            UUID.class,
            actorId);
    String validConfig =
        jdbc.queryForObject(
            "select config::text from model where id = ?", String.class, defaultModelId);
    UUID overrideModelId = UUID.randomUUID();
    UUID providerId =
        jdbc.queryForObject(
            "select provider_id from model where id = ?", UUID.class, defaultModelId);
    jdbc.update(
        "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id,"
            + " description, config) values (?, ?, ?, 'MODEL', ?, ?, ?, ?::jsonb)",
        overrideModelId,
        actorId,
        "override-" + overrideModelId,
        providerId,
        "acceptance-stub",
        "branch override model",
        validConfig);
    var space = chatSpaces.create(actorId, "manual override " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    UUID threadId =
        sessionCreation
            .create(
                actorId,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "manual override",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    agentId,
                    null))
            .threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000), overrideModelId);
    await(() -> closedInputTurns(threadId) == 1, "first override source turn");
    submitTurn(threadId, "word ".repeat(8_000), overrideModelId);
    await(() -> closedInputTurns(threadId) == 2, "second override source turn");
    stopDispatcherAndAwaitWork(threadId);
    jdbc.update(
        "update model set config = config || '{\"limit\": {\"context\": 1000, \"output\": 100}}'::jsonb"
            + " where id = ?",
        defaultModelId);

    UUID expectedHead = threadHead(threadId);
    mvc.perform(
            get("/api/harness/threads/{threadId}/compaction-availability", threadId)
                .cookie(actorCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.available").value(true));
    mvc.perform(compact(threadId, expectedHead, actorCookie)).andExpect(status().isAccepted());
    TurnStartPayload parentStart = openCompactionStart(threadId);
    assertEquals(TurnStartReason.COMPACTION, parentStart.reason());
    assertEquals(
        overrideModelId, BuiltinExecution.parse(parentStart.settings().execution()).modelId());

    startDispatcher(null);
    await(() -> compactionEnd(threadId).isPresent(), "override manual summary settlement");
    assertEquals(TurnEndOutcome.COMPLETED, compactionEnd(threadId).orElseThrow().outcome());
  }

  @Test
  void concurrentTurnAfterCompactionSelectionRejectsFreezeWithoutRollingBackOtherActor()
      throws Exception {
    var space = chatSpaces.create(actorId, "compaction interleave " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    String username = "interleave-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, WebAccountTestFixture.ADMIN_PASSWORD, StudioRole.USER);
    var memberCookie =
        new Cookie(
            "studio_session",
            accounts.login(username, WebAccountTestFixture.ADMIN_PASSWORD).token());
    chatSpaces.putMember(actorId, space.id(), member.id(), Role.MEMBER);
    UUID threadId =
        sessionCreation
            .create(
                actorId,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "compaction interleave",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    agentId,
                    null))
            .threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 1, "interleaving source turn");
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 2, "second interleaving source turn");
    stopDispatcherAndAwaitWork(threadId);
    runtime.stopRoot(threadId);
    UUID selectedHead = threadHead(threadId);

    CountDownLatch selected = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);
    AtomicBoolean gateArmed = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              Selection selection = invocation.getArgument(0);
              if (selection.purpose() == Purpose.COMPACTION
                  && gateArmed.compareAndSet(true, false)) {
                selected.countDown();
                assertFalse(
                    TransactionSynchronizationManager.isActualTransactionActive(),
                    "phase-B preparation must run outside the selection transaction");
                if (!proceed.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                  throw new AssertionError("timed out at phase-B preparation gate");
                }
              }
              return invocation.callRealMethod();
            })
        .when(turnPreparation)
        .prepare(any(Selection.class));

    ExecutorService request = Executors.newSingleThreadExecutor(threads("compaction-interleave-"));
    executors.add(request);
    var compactionRequest =
        request.submit(
            () -> mvc.perform(compact(threadId, selectedHead, memberCookie)).andReturn());
    try {
      assertTrue(
          selected.await(PHASE_B_AWAIT_SECONDS, TimeUnit.SECONDS), "phase B must reach prepare");
      startDispatcher(null);
      submitTurn(threadId, "permitted concurrent owner turn");
      await(() -> closedInputTurns(threadId) == 3, "third concurrent input completion");
      stopDispatcherAndAwaitWork(threadId);
      var afterPermittedTurn = persistedFacts(threadId);
      UUID permittedHead = threadHead(threadId);
      assertNotEquals(selectedHead, permittedHead);
      proceed.countDown();
      var rejected = compactionRequest.get(AWAIT_SECONDS, TimeUnit.SECONDS);
      assertEquals(
          409, rejected.getResponse().getStatus(), rejected.getResponse().getContentAsString());
      assertEquals(
          "TURN_HEAD_CHANGED",
          mapper.readTree(rejected.getResponse().getContentAsString()).path("reason").asText());
      assertEquals(permittedHead, threadHead(threadId));
      assertEquals(
          afterPermittedTurn, persistedFacts(threadId), "rejected compaction must add no writes");
      assertEquals(0, compactionStarts(threadId));
    } finally {
      proceed.countDown();
    }
  }

  @Test
  void revokedAgentShareAfterCompactionSelectionReturnsNotFoundWithoutWrites() throws Exception {
    var space = chatSpaces.create(actorId, "compaction revocation interleave " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    String username = "revoke-" + UUID.randomUUID().toString().substring(0, 8);
    var member = accounts.create(username, WebAccountTestFixture.ADMIN_PASSWORD, StudioRole.USER);
    var memberCookie =
        new Cookie(
            "studio_session",
            accounts.login(username, WebAccountTestFixture.ADMIN_PASSWORD).token());
    chatSpaces.putMember(actorId, space.id(), member.id(), Role.MEMBER);
    UUID threadId =
        sessionCreation
            .create(
                actorId,
                space.id(),
                UUID.randomUUID(),
                new ChatSpaceSessionCreateDTO(
                    "compaction revocation interleave",
                    null,
                    environmentId,
                    "/workspace",
                    WorkspaceMode.EXISTING,
                    agentId,
                    null))
            .threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 1, "first revocation source turn");
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 2, "second revocation source turn");
    stopDispatcherAndAwaitWork(threadId);
    runtime.stopRoot(threadId);
    UUID selectedHead = threadHead(threadId);

    CountDownLatch selected = new CountDownLatch(1);
    CountDownLatch proceed = new CountDownLatch(1);
    AtomicBoolean gateArmed = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              Selection selection = invocation.getArgument(0);
              if (selection.purpose() == Purpose.COMPACTION
                  && gateArmed.compareAndSet(true, false)) {
                selected.countDown();
                assertFalse(
                    TransactionSynchronizationManager.isActualTransactionActive(),
                    "phase-B preparation must run outside the selection transaction");
                if (!proceed.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                  throw new AssertionError("timed out at phase-B preparation gate");
                }
              }
              return invocation.callRealMethod();
            })
        .when(turnPreparation)
        .prepare(any(Selection.class));

    ExecutorService request = Executors.newSingleThreadExecutor(threads("compaction-revoke-"));
    executors.add(request);
    var compactionRequest =
        request.submit(
            () -> mvc.perform(compact(threadId, selectedHead, memberCookie)).andReturn());
    try {
      assertTrue(
          selected.await(PHASE_B_AWAIT_SECONDS, TimeUnit.SECONDS), "phase B must reach prepare");
      mvc.perform(
              delete("/api/chat-spaces/{spaceId}/agents/{agentId}", space.id(), agentId)
                  .cookie(actorCookie)
                  .header("Origin", ORIGIN))
          .andExpect(status().isOk());
      var afterRevocation = persistedFacts(threadId);
      UUID unchangedHead = threadHead(threadId);
      proceed.countDown();
      var rejected = compactionRequest.get(AWAIT_SECONDS, TimeUnit.SECONDS);
      assertEquals(
          404, rejected.getResponse().getStatus(), rejected.getResponse().getContentAsString());
      assertEquals(
          "RESOURCE_NOT_FOUND",
          mapper.readTree(rejected.getResponse().getContentAsString()).path("reason").asText());
      assertEquals(unchangedHead, threadHead(threadId));
      assertEquals(
          afterRevocation,
          persistedFacts(threadId),
          "requalification rejection must add no writes");
      assertEquals(0, compactionStarts(threadId));
    } finally {
      proceed.countDown();
    }
  }

  private MockHttpServletRequestBuilder compact(UUID threadId, UUID expectedHead, Cookie actor) {
    return post("/api/harness/threads/{threadId}/compact", threadId)
        .cookie(actor)
        .header("Origin", ORIGIN)
        .contentType(MediaType.APPLICATION_JSON)
        .content(mapper.writeValueAsString(Map.of("expectedHeadEntryId", expectedHead.toString())));
  }

  private boolean completedBranchInput(UUID childId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(childId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .filter(entry -> entry.payload() instanceof TurnEndPayload)
                .map(entry -> (TurnEndPayload) entry.payload())
                .anyMatch(
                    end ->
                        tx.entries()
                                .find(end.turnStartEntryId())
                                .map(Entry::payload)
                                .filter(TurnStartPayload.class::isInstance)
                                .map(TurnStartPayload.class::cast)
                                .filter(
                                    start ->
                                        start.reason() == TurnStartReason.COMPACTION_BRANCH_INPUT)
                                .isPresent()
                            && end.outcome() == TurnEndOutcome.COMPLETED));
  }

  private long compactionStarts(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .filter(entry -> entry.payload() instanceof TurnStartPayload)
                .map(entry -> (TurnStartPayload) entry.payload())
                .filter(start -> start.reason() == TurnStartReason.COMPACTION)
                .count());
  }

  private Map<String, Object> persistedFacts(UUID threadId) {
    return jdbc.queryForMap(
        """
        select version,
          (select count(*) from harness_entry) as entries,
          (select count(*) from harness_thread) as threads,
          (select count(*) from harness_thread_join) as joins,
          (select count(*) from harness_thread_command) as commands,
          (select count(*) from durable_work) as work
        from harness_thread where id = ?
        """,
        threadId);
  }

  private void submitTurn(UUID threadId, String text) throws Exception {
    awaitExecutionTreeIdle(threadId);
    submitTurnBody(
        threadId,
        Map.of(
            "expectedHeadEntryId", threadHead(threadId).toString(),
            "agentId", agentId.toString(),
            "contents", List.of(Map.of("type", "TEXT", "text", text))));
  }

  private void submitTurn(UUID threadId, String text, UUID modelOverride) throws Exception {
    awaitExecutionTreeIdle(threadId);
    submitTurnBody(
        threadId,
        Map.of(
            "expectedHeadEntryId", threadHead(threadId).toString(),
            "agentId", agentId.toString(),
            "modelOverride",
                Map.of(
                    "type", "BUILTIN", "modelId", modelOverride.toString(), "variant", "default"),
            "contents", List.of(Map.of("type", "TEXT", "text", text))));
  }

  private void submitTurnBody(UUID threadId, Map<String, Object> body) throws Exception {
    mvc.perform(
            post("/api/harness/threads/{threadId}/turns", threadId)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)))
        .andExpect(status().isOk());
  }

  private void startDispatcher(Consumer<ClaimedWork> threadWork) {
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(
            Duration.ofSeconds(30), Duration.ofMillis(20), Duration.ofMillis(20), 32);
    ExecutorService drain = Executors.newSingleThreadExecutor(threads("stopped-compaction-drain-"));
    ExecutorService workers =
        new ThreadPoolExecutor(
            3,
            3,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            threads("stopped-compaction-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("stopped-compaction-poll-"));
    executors.add(drain);
    executors.add(workers);
    executors.add(poll);
    dispatcherExecutors = List.of(drain, workers, poll);
    dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drain,
            workers,
            poll,
            Map.of(
                WorkTargetType.THREAD,
                threadWork == null ? threadProcessor::process : threadWork,
                WorkTargetType.TOOL,
                toolProcessor::process,
                BuiltinWorkType.MODEL,
                modelProcessor::process));
    dispatcher.start();
  }

  /**
   * {@link HarnessWorkDispatcher#stop()} does not wait for tasks it already accepted. Reads of the
   * thread version, head or facts must follow their final writes, so this waits for the
   * dispatcher's drain, worker and poll executors to finish. MODEL work is then completed on
   * ModelProcessor's separate execution executor: its later exit confirmation persists the DRIVER
   * exit fact and touches the thread version without appending an entry. Wait for that fact for
   * every closed input turn before reading thread state.
   */
  private void stopDispatcherAndAwaitWork(UUID threadId) throws InterruptedException {
    dispatcher.stop();
    dispatcher = null;
    for (ExecutorService executor : dispatcherExecutors) {
      executor.shutdown();
    }
    for (ExecutorService executor : dispatcherExecutors) {
      assertTrue(
          executor.awaitTermination(AWAIT_SECONDS, TimeUnit.SECONDS),
          "stopped dispatcher work did not finish");
    }
    dispatcherExecutors = List.of();
    await(
        () -> confirmedInputExecutionExits(threadId) == closedInputTurns(threadId),
        "input model execution exit facts");
  }

  private long confirmedInputExecutionExits(UUID threadId) {
    return jdbc.queryForObject(
        "select count(distinct fact.turn_start_entry_id) from harness_execution_exit fact "
            + "join harness_entry turn_start on turn_start.id = fact.turn_start_entry_id "
            + "where fact.thread_id = ? and fact.kind = 'DRIVER' "
            + "and fact.status = 'STUDIO_EXITED' and turn_start.kind = 'TURN_START' "
            + "and turn_start.payload ->> 'reason' = 'INPUT'",
        Long.class,
        threadId);
  }

  private long closedInputTurns(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .filter(
                    entry ->
                        entry.payload() instanceof TurnEndPayload end
                            && tx.entries().find(end.turnStartEntryId()).orElseThrow().payload()
                                instanceof TurnStartPayload start
                            && start.reason() == TurnStartReason.INPUT
                            && end.outcome() == TurnEndOutcome.COMPLETED)
                .count());
  }

  private TurnStartPayload openCompactionStart(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadCurrent(tx.threads().find(threadId).orElseThrow().headEntryId())
                .openTurnStart()
                .stream()
                .map(entry -> (TurnStartPayload) entry.payload())
                .filter(start -> start.reason() == TurnStartReason.COMPACTION)
                .findFirst()
                .orElseThrow());
  }

  private Optional<TurnEndPayload> compactionEnd(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .filter(entry -> entry.payload() instanceof TurnEndPayload)
                .map(entry -> (TurnEndPayload) entry.payload())
                .filter(
                    end -> {
                      var start = tx.entries().find(end.turnStartEntryId()).orElseThrow();
                      return start.payload() instanceof TurnStartPayload payload
                          && payload.reason() == TurnStartReason.COMPACTION;
                    })
                .findFirst());
  }

  private UUID threadHead(UUID threadId) {
    return store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
  }

  private ThreadExecutionControl threadStateControl(UUID threadId) {
    return store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().executionControl());
  }

  private void await(BooleanSupplier condition, String description) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("timed out waiting for " + description);
  }

  private static ThreadFactory threads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return task -> {
      Thread thread = new Thread(task, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  @Configuration(proxyBeanMethods = false)
  static class CapabilityConfiguration {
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
  }

  @Configuration(proxyBeanMethods = false)
  static class GatewayConfiguration {
    @Bean
    @Primary
    SingleModelGateway singleModelGateway() {
      return SingleModelGateway.of(
          execution ->
              new ModelGateway.Admitted() {
                @Override
                public ModelGateway.Outcome run(ModelGateway.Sink sink) {
                  return new ModelGateway.Succeeded(
                      new ProviderCompletion(
                          new ProviderResponse(
                              "seed response",
                              null,
                              List.of(),
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(8, 2, 0, 0, Map.of(), 0L, 10L),
                              null,
                              null)));
                }

                @Override
                public void close() {}
              });
    }
  }
}
