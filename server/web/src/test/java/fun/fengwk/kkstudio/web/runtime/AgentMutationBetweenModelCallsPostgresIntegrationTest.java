package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentUpdateDTO;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

/**
 * Real PostgreSQL and Runtime checks for current-Agent revalidation between two model calls of one
 * turn.
 */
@Import({
  AgentMutationBetweenModelCallsPostgresIntegrationTest.GatewayConfiguration.class,
  AgentMutationBetweenModelCallsPostgresIntegrationTest.CapabilityConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AgentMutationBetweenModelCallsPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String CWD = "/workspace";
  private static final long AWAIT_SECONDS = 15;

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private StudioAccountService accounts;
  @Autowired private HarnessStore store;
  @Autowired private HarnessRuntime runtime;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private AgentService agents;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private ControlledGateway gateway;
  @Autowired private SystemSettingsService settings;

  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID actorId;
  private UUID modelId;
  private UUID environmentId;
  private HarnessWorkDispatcher dispatcher;
  private final List<ExecutorService> executors = new ArrayList<>();

  @BeforeEach
  void setUp() {
    gateway.reset();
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
    mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(accountFilter).build();
    actorId = WebAccountTestFixture.adminUserId(jdbc);
    actorCookie =
        new Cookie(
            "studio_session",
            accounts
                .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
                .token());
    modelId =
        jdbc.queryForObject(
            "select id from model where name = 'acceptance-stub' and owner_user_id = ?",
            UUID.class,
            actorId);
    environmentId = UUID.randomUUID();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        actorId,
        "agent-mutation-" + environmentId);
  }

  @AfterEach
  void stopDispatcher() throws InterruptedException {
    if (dispatcher != null) {
      dispatcher.stop();
      dispatcher = null;
    }
    for (ExecutorService executor : executors) {
      executor.shutdownNow();
    }
    for (ExecutorService executor : executors) {
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    }
    executors.clear();
  }

  @Test
  void agentSwitchingToLocalBetweenModelCallsFailsTurnAndNextTurnCompletes() throws Exception {
    UUID agentId = createBuiltinAgent("switch-to-local", List.of("shell"));
    UUID threadId = createThread(agentId);

    CountDownLatch continuationReady = new CountDownLatch(1);
    CountDownLatch mutationApplied = new CountDownLatch(1);
    AtomicBoolean gated = new AtomicBoolean(false);
    startDispatcher(
        claim -> {
          if (gateway.calls() >= 1 && gated.compareAndSet(false, true)) {
            continuationReady.countDown();
            awaitLatch(mutationApplied, "Agent mutation release");
          }
          threadProcessor.process(claim);
        });

    submit(threadId, agentId, "start the turn");
    assertTrue(
        continuationReady.await(AWAIT_SECONDS, TimeUnit.SECONDS),
        () -> "continuation never reached; calls=" + gateway.calls() + describeHistory(threadId));
    assertEquals(1, gateway.calls());

    AgentDTO current = currentAgent(agentId);
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.getVersion());
    update.setDriver("local");
    update.setEnvironmentId(environmentId);
    update.setRuntime("pi");
    update.setTools(List.of());
    update.setSkillIds(List.of());
    update.setSubagentIds(List.of());
    update.setLaunchArgs(List.of());
    agents.updateAgent(actorId, agentId, update);
    mutationApplied.countDown();

    await(
        () -> hasAssistantError(threadId, "Agent driver changed from builtin to local"),
        "deterministic Local switch rejection",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.FAILED);
    assertEquals(1, gateway.calls());
    await(
        () -> runtime.getThreadSnapshot(threadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "idle after rejection",
        threadId);

    UUID usableAgentId = createBuiltinAgent("usable-after-local", List.of());
    gateway.replyText("usable answer after local switch");
    submit(threadId, usableAgentId, "usable turn");
    await(
        () -> lastCompletedTurnFor(threadId, usableAgentId),
        "completed turn after Local switch",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.COMPLETED);
    assertEquals(2, gateway.calls());
    assertLastTurnAgent(threadId, usableAgentId);
  }

  @Test
  void agentDeletionBetweenModelCallsFailsTurnAndNextTurnCompletes() throws Exception {
    UUID agentId = createBuiltinAgent("delete-between-calls", List.of("shell"));
    UUID threadId = createThread(agentId);

    CountDownLatch continuationReady = new CountDownLatch(1);
    CountDownLatch mutationApplied = new CountDownLatch(1);
    AtomicBoolean gated = new AtomicBoolean(false);
    startDispatcher(
        claim -> {
          if (gateway.calls() >= 1 && gated.compareAndSet(false, true)) {
            continuationReady.countDown();
            awaitLatch(mutationApplied, "Agent deletion release");
          }
          threadProcessor.process(claim);
        });

    submit(threadId, agentId, "start the deleted-agent turn");
    assertTrue(
        continuationReady.await(AWAIT_SECONDS, TimeUnit.SECONDS),
        () -> "continuation never reached; calls=" + gateway.calls() + describeHistory(threadId));
    assertEquals(1, gateway.calls());

    AgentDTO current = currentAgent(agentId);
    agents.deleteAgent(actorId, agentId, current.getVersion());
    mutationApplied.countDown();

    await(
        () -> hasTurnEnd(threadId, TurnEndOutcome.STOPPED, TurnEndReason.ACCESS_REVOKED),
        "access revocation stop for deleted Agent",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.STOPPED);
    assertEquals(1, gateway.calls());
    await(
        () -> runtime.getThreadSnapshot(threadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "idle after deletion stop",
        threadId);

    UUID usableAgentId = createBuiltinAgent("usable-after-deletion", List.of());
    gateway.replyText("usable answer after deletion");
    submit(threadId, usableAgentId, "second usable turn");
    await(
        () -> lastCompletedTurnFor(threadId, usableAgentId),
        "completed turn after Agent deletion",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.COMPLETED);
    assertEquals(2, gateway.calls());
    assertLastTurnAgent(threadId, usableAgentId);
  }

  @Test
  void switchingToSmallContextModelBetweenCallsCompactsWithPreviousModelThenContinues()
      throws Exception {
    UUID smallModelId = createSmallContextModel();
    UUID agentId = createBuiltinAgent("small-window-compaction", List.of("shell"));
    UUID threadId = createThread(agentId);

    gateway.reset();
    gateway.scriptText("first seed answer");
    gateway.scriptText("second seed answer");
    gateway.scriptToolCall("call-job-list", "job_list", "{}");
    gateway.scriptText("compaction summary");
    gateway.scriptText("small model answer");
    CountDownLatch continuationReady = new CountDownLatch(1);
    CountDownLatch mutationApplied = new CountDownLatch(1);
    AtomicBoolean gated = new AtomicBoolean(false);
    startDispatcher(
        claim -> {
          if (gateway.calls() >= 3 && gated.compareAndSet(false, true)) {
            continuationReady.countDown();
            awaitLatch(mutationApplied, "Agent mutation release");
          }
          threadProcessor.process(claim);
        });

    submit(threadId, agentId, "word ".repeat(8_000));
    await(() -> closedTurnCount(threadId) >= 1, "first seed turn", threadId);
    submit(threadId, agentId, "word ".repeat(2_000));
    await(() -> closedTurnCount(threadId) >= 2, "second seed turn", threadId);
    submit(threadId, agentId, "use a tool");
    assertTrue(
        continuationReady.await(AWAIT_SECONDS, TimeUnit.SECONDS),
        () -> "continuation never reached; calls=" + gateway.calls() + describeHistory(threadId));
    assertEquals(3, gateway.calls());

    AgentDTO current = currentAgent(agentId);
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.getVersion());
    update.setDriver("builtin");
    update.setDefaultModelId(smallModelId);
    update.setVariant("default");
    update.setTools(List.of("shell"));
    update.setSkillIds(List.of());
    update.setSubagentIds(List.of());
    agents.updateAgent(actorId, agentId, update);
    mutationApplied.countDown();

    await(() -> gateway.calls() >= 5, "small-model continuation after compaction", threadId);
    await(
        () -> runtime.getThreadSnapshot(threadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "idle after small-model continuation",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.COMPLETED);
    assertEquals(5, gateway.calls());
    String large = new FrozenModelIdentity(actorId, modelId).encode();
    String small = new FrozenModelIdentity(actorId, smallModelId).encode();
    assertEquals(
        List.of(large, large, large, large, small),
        gateway.requests().stream().map(request -> request.model().modelName()).toList());
  }

  @Test
  void transientRetryUsesFrozenRequestSpecWhileNextCallUsesUpdatedAgent() throws Exception {
    var currentSettings = settings.get();
    var updateSettings = new SystemSettingsUpdateDTO();
    BeanUtils.copyProperties(currentSettings, updateSettings);
    updateSettings.setExpectedVersion(currentSettings.getVersion());
    updateSettings.getAiRuntime().setRetryMaxRetries(1);
    updateSettings.getAiRuntime().setRetryBackoffStrategy(InvocationRetryBackoffStrategy.FIXED);
    updateSettings.getAiRuntime().setRetryBaseDelayMillis(1L);
    updateSettings.getAiRuntime().setRetryMaxDelayMillis(1L);
    settings.update(updateSettings);

    UUID smallModelId = createSmallContextModel();
    UUID agentId = createBuiltinAgent("retry-frozen-request", List.of("shell"), "initial prompt");
    UUID threadId = createThread(agentId);
    gateway.reset();
    gateway.scriptFailure(ProviderErrorKind.TRANSIENT, "transient failure");
    gateway.scriptToolCall("call-job-list", "job_list", "{}");
    gateway.scriptText("updated agent answer");
    CountDownLatch retryClaimed = new CountDownLatch(1);
    CountDownLatch allowRetry = new CountDownLatch(1);
    AtomicBoolean gated = new AtomicBoolean(false);
    startDispatcher(
        threadProcessor::process,
        claim -> {
          if (gateway.calls() >= 1 && gated.compareAndSet(false, true)) {
            retryClaimed.countDown();
            awaitLatch(allowRetry, "Agent mutation release");
          }
          modelProcessor.process(claim);
        });

    submit(threadId, agentId, "start the retried turn");
    assertTrue(
        retryClaimed.await(AWAIT_SECONDS, TimeUnit.SECONDS),
        () -> "retry claim never reached; calls=" + gateway.calls() + describeHistory(threadId));
    assertEquals(1, gateway.calls());

    AgentDTO current = currentAgent(agentId);
    AgentUpdateDTO update = new AgentUpdateDTO();
    update.setExpectedVersion(current.getVersion());
    update.setDriver("builtin");
    update.setDefaultModelId(smallModelId);
    update.setVariant("default");
    update.setSystemPrompt("updated prompt");
    update.setTools(List.of("shell"));
    update.setSkillIds(List.of());
    update.setSubagentIds(List.of());
    agents.updateAgent(actorId, agentId, update);
    allowRetry.countDown();

    await(() -> gateway.calls() >= 3, "retry and next model call", threadId);
    await(
        () -> runtime.getThreadSnapshot(threadId).runtimeStatus() == ThreadRuntimeStatus.IDLE,
        "idle after retried turn",
        threadId);
    assertLastTurnEnd(threadId, TurnEndOutcome.COMPLETED);
    assertEquals(3, gateway.calls());
    List<ProviderRequest> requests = gateway.requests();
    String large = new FrozenModelIdentity(actorId, modelId).encode();
    String small = new FrozenModelIdentity(actorId, smallModelId).encode();
    assertEquals(large, requests.get(0).model().modelName());
    assertTrue(requests.get(0).systemInstruction().contains("initial prompt"));
    assertEquals(large, requests.get(1).model().modelName());
    assertTrue(requests.get(1).systemInstruction().contains("initial prompt"));
    assertFalse(requests.get(1).systemInstruction().contains("updated prompt"));
    assertEquals(small, requests.get(2).model().modelName());
    assertTrue(requests.get(2).systemInstruction().contains("updated prompt"));
  }

  private UUID createSmallContextModel() {
    UUID smallModelId = UUID.randomUUID();
    jdbc.update(
        """
        insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id,
          description, config)
        select ?, owner_user_id, ?, kind, provider_id, upstream_model_id, ?,
          jsonb_set(jsonb_set(config, '{limit,context}', '4096'::jsonb), '{limit,output}', '512'::jsonb)
        from model where id = ?
        """,
        smallModelId,
        "small-" + smallModelId,
        "small window model",
        modelId);
    return smallModelId;
  }

  private int closedTurnCount(UUID threadId) {
    return (int)
        history(threadId).stream()
            .filter(entry -> entry.payload() instanceof TurnEndPayload)
            .count();
  }

  private UUID createBuiltinAgent(String name, List<String> tools) {
    return createBuiltinAgent(name, tools, null);
  }

  private UUID createBuiltinAgent(String name, List<String> tools, String systemPrompt) {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName(name + "-" + UUID.randomUUID());
    dto.setDriver("builtin");
    dto.setDefaultModelId(modelId);
    dto.setVariant("default");
    dto.setSystemPrompt(systemPrompt);
    dto.setTools(tools);
    dto.setSkillIds(List.of());
    dto.setSubagentIds(List.of());
    return agents.createAgent(actorId, dto).getId();
  }

  private UUID createThread(UUID agentId) throws Exception {
    var space = chatSpaces.create(actorId, "agent mutation " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    var result =
        sessionCreation.create(
            actorId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "agent mutation", null, environmentId, CWD, WorkspaceMode.EXISTING, agentId, null));
    return result.threadId();
  }

  private UUID submit(UUID threadId, UUID agentId, String text) throws Exception {
    awaitExecutionTreeIdle(threadId);
    UUID expectedHead =
        store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
    String body =
        mapper.writeValueAsString(
            Map.of(
                "expectedHeadEntryId", expectedHead.toString(),
                "agentId", agentId.toString(),
                "contents", List.of(Map.of("type", "TEXT", "text", text))));
    var result =
        mvc.perform(
                post("/api/harness/threads/{threadId}/turns", threadId)
                    .cookie(actorCookie)
                    .header("Origin", ORIGIN)
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
            .andExpect(status().isOk())
            .andReturn();
    return UUID.fromString(
        mapper.readTree(result.getResponse().getContentAsString()).path("turnId").asText());
  }

  private void startDispatcher(Consumer<ClaimedWork> threadHandler) {
    startDispatcher(threadHandler, modelProcessor::process);
  }

  private void startDispatcher(
      Consumer<ClaimedWork> threadHandler, Consumer<ClaimedWork> modelHandler) {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 32);
    ExecutorService drain = Executors.newSingleThreadExecutor(threads("agent-mutation-drain-"));
    ExecutorService workers =
        new ThreadPoolExecutor(
            3,
            3,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            threads("agent-mutation-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("agent-mutation-poll-"));
    executors.add(drain);
    executors.add(workers);
    executors.add(poll);
    dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            config,
            drain,
            workers,
            poll,
            Map.of(
                WorkTargetType.THREAD, threadHandler,
                WorkTargetType.TOOL, toolProcessor::process,
                BuiltinWorkType.MODEL, modelHandler));
    dispatcher.start();
  }

  private boolean hasAssistantError(UUID threadId, String message) {
    return history(threadId).stream()
        .map(Entry::payload)
        .filter(AssistantErrorPayload.class::isInstance)
        .map(AssistantErrorPayload.class::cast)
        .anyMatch(error -> error.error().message().equals(message));
  }

  private boolean hasTurnEnd(UUID threadId, TurnEndOutcome outcome, TurnEndReason reason) {
    return history(threadId).stream()
        .map(Entry::payload)
        .filter(TurnEndPayload.class::isInstance)
        .map(TurnEndPayload.class::cast)
        .anyMatch(end -> end.outcome() == outcome && end.reason() == reason);
  }

  private AgentDTO currentAgent(UUID agentId) {
    return agents.listAgents(actorId).stream()
        .filter(agent -> agent.getId().equals(agentId))
        .findFirst()
        .orElseThrow();
  }

  private boolean lastCompletedTurnFor(UUID threadId, UUID agentId) {
    List<Entry> history = history(threadId);
    EntryPayload last = history.getLast().payload();
    if (!(last instanceof TurnEndPayload end) || end.outcome() != TurnEndOutcome.COMPLETED) {
      return false;
    }
    TurnStartPayload start =
        history.stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .reduce((first, second) -> second)
            .orElseThrow();
    return start.settings() != null && start.settings().agentId().equals(agentId);
  }

  private void assertLastTurnEnd(UUID threadId, TurnEndOutcome expected) {
    EntryPayload payload = history(threadId).getLast().payload();
    TurnEndPayload end = (TurnEndPayload) payload;
    assertEquals(expected, end.outcome());
  }

  private void assertLastTurnAgent(UUID threadId, UUID expectedAgentId) {
    TurnStartPayload start =
        history(threadId).stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .filter(candidate -> candidate.reason() == TurnStartReason.INPUT)
            .reduce((first, second) -> second)
            .orElseThrow();
    assertNotNull(start.settings());
    assertEquals(expectedAgentId, start.settings().agentId());
  }

  private List<Entry> history(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx.entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries());
  }

  private String describeHistory(UUID threadId) {
    return history(threadId).stream()
        .map(
            entry -> {
              EntryPayload payload = entry.payload();
              if (payload instanceof TurnStartPayload start) {
                return "START(" + start.reason() + ")";
              }
              if (payload instanceof TurnEndPayload end) {
                return "END(" + end.outcome() + "," + end.reason() + ")";
              }
              if (payload instanceof AssistantErrorPayload error) {
                return "ERROR(" + error.error().code() + "," + error.error().message() + ")";
              }
              return payload.getClass().getSimpleName();
            })
        .toList()
        .toString();
  }

  private void await(BooleanSupplier condition, String description, UUID threadId)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError(
        "timed out waiting for " + description + "; history=" + describeHistory(threadId));
  }

  private static void awaitLatch(CountDownLatch latch, String description) {
    try {
      if (!latch.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for " + description);
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for " + description, interrupted);
    }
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
    ControlledGateway controlledGateway() {
      return new ControlledGateway();
    }
  }

  static final class ControlledGateway extends SingleModelGateway {
    private final AtomicInteger calls = new AtomicInteger();
    private final Deque<ModelGateway.Outcome> scripted = new ArrayDeque<>();
    private final List<ProviderRequest> requests = new ArrayList<>();
    private volatile String text = "scripted answer";

    int calls() {
      return calls.get();
    }

    synchronized List<ProviderRequest> requests() {
      return List.copyOf(requests);
    }

    void replyText(String value) {
      text = value;
    }

    synchronized void scriptText(String value) {
      scripted.add(new Succeeded(new ProviderCompletion(response(value, List.of()))));
    }

    synchronized void scriptToolCall(String callId, String toolName, String argumentsJson) {
      scripted.add(
          new Succeeded(
              new ProviderCompletion(
                  response(null, List.of(new ProviderToolCall(callId, toolName, argumentsJson))))));
    }

    synchronized void scriptFailure(ProviderErrorKind kind, String message) {
      scripted.add(new Failed(new ModelInvocationError(kind, message)));
    }

    synchronized void reset() {
      calls.set(0);
      scripted.clear();
      requests.clear();
      text = "scripted answer";
    }

    @Override
    public Admission admit(Execution execution) {
      int call;
      ModelGateway.Outcome outcome;
      synchronized (this) {
        requests.add(execution.request());
        call = calls.incrementAndGet();
        outcome = scripted.poll();
        if (outcome == null) {
          ProviderResponse response =
              call == 1
                  ? response(null, List.of(new ProviderToolCall("call-job-list", "job_list", "{}")))
                  : response(text, List.of());
          outcome = new Succeeded(new ProviderCompletion(response));
        }
      }
      ModelGateway.Outcome selected = outcome;
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          return selected;
        }

        @Override
        public void close() {}
      };
    }

    private static ProviderResponse response(String text, List<ProviderToolCall> toolCalls) {
      return new ProviderResponse(
          text,
          null,
          toolCalls,
          GenerationStopReason.COMPLETE,
          new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L),
          null,
          null);
    }
  }
}
