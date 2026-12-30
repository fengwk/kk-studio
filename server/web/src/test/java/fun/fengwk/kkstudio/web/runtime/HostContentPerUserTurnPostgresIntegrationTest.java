package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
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
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.catalog.SkillTestData;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.AgentCreateDTO;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Real PostgreSQL and Runtime acceptance for host rules and skills frozen once per user turn and
 * projected into every later request of the same execution.
 */
@Import({
  HostContentPerUserTurnPostgresIntegrationTest.GatewayConfiguration.class,
  HostContentPerUserTurnPostgresIntegrationTest.CapabilityConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class HostContentPerUserTurnPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String CWD = "/workspace";
  private static final long AWAIT_SECONDS = 15;
  private static final String RULE_MARKER = "HOST_RULE_MARKER_71c";
  private static final String SKILL_MARKER = "HOST_SKILL_MARKER_71c";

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
  @Autowired private SystemSettingsService settings;
  @Autowired private RecordingGateway gateway;

  private MockMvc mvc;
  private Cookie actorCookie;
  private Long actorId;
  private Long modelId;
  private Long environmentId;
  private final AtomicInteger hostReads = new AtomicInteger();
  private HarnessWorkDispatcher dispatcher;
  private final List<ExecutorService> executors = new ArrayList<>();

  @BeforeEach
  void setUp() {
    gateway.reset();
    hostReads.set(0);
    setCompactionKeepRecent(1);
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation ->
                Optional.of(
                    new HostStamp(
                        invocation.getArgument(0),
                        UUID.fromString("00000000-0000-4000-8000-000000000002"))));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenAnswer(
            invocation -> {
              hostReads.incrementAndGet();
              return new HostAgentContext(
                  List.of(
                      new HostAgentContext.Skill(
                          "host-skill", "skill description " + SKILL_MARKER, "/skills/host-skill")),
                  List.of(
                      new HostAgentContext.Rule(
                          "/workspace/AGENTS.md", "rule content " + RULE_MARKER)));
            });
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
            Long.class,
            actorId);
    environmentId = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        actorId,
        "host-content-" + environmentId);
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
  void hostContentIsReadOncePerUserTurnAndSurvivesContinuationNotificationAndCompaction()
      throws Exception {
    Long agentId = createHostContentAgent();
    Long threadId = createThread(agentId);
    gateway.script(
        toolCall("call-job-list", "job_list", "{}"),
        text("continuation answer"),
        text("notification answer"),
        text("compaction summary"),
        text("post-compaction answer"));
    startDispatcher();

    submit(threadId, agentId, "first prompt");
    await(
        () -> gateway.calls() == 2 && isIdle(threadId) && lastTurnCompleted(threadId),
        "initial turn and continuation",
        threadId);
    assertEquals(1, hostReads.get());
    assertAllRequestsContainHostContent(2);

    enqueueNotification(threadId, "notification input");
    await(
        () -> gateway.calls() == 3 && isIdle(threadId) && lastTurnCompleted(threadId),
        "notification-only INPUT turn",
        threadId);
    assertEquals(1, hostReads.get());
    assertAllRequestsContainHostContent(3);

    compactIdle(threadId);
    await(
        () -> gateway.calls() == 4 && hasCompactionPayload(threadId) && isIdle(threadId),
        "manual idle compaction summary",
        threadId);
    assertEquals(1, hostReads.get());
    assertAllRequestsContainHostContent(4);

    submit(threadId, agentId, "after compaction");
    await(
        () -> gateway.calls() == 5 && isIdle(threadId) && lastTurnCompleted(threadId),
        "post-compaction model call",
        threadId);
    assertEquals(2, hostReads.get());
    assertAllRequestsContainHostContent(5);
    assertLatestBaselineAfterCompaction(threadId);
  }

  private Long createHostContentAgent() {
    AgentCreateDTO dto = new AgentCreateDTO();
    dto.setName("host-content-" + UUID.randomUUID());
    dto.setDriver("builtin");
    dto.setDefaultModelId(modelId);
    dto.setVariant("default");
    dto.setTools(List.of("read", "shell"));
    dto.setSkillIds(
        List.of(SkillTestData.insertSkill(JdbcClient.create(jdbc), actorId, "host-skill")));
    dto.setSubagentIds(List.of());
    return agents.createAgent(actorId, dto).getId();
  }

  private Long createThread(Long agentId) throws Exception {
    var space = chatSpaces.create(actorId, "host content " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    var result =
        sessionCreation.create(
            actorId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "host content", null, environmentId, CWD, WorkspaceMode.EXISTING, agentId, null));
    return result.threadId();
  }

  private void setCompactionKeepRecent(int tokens) {
    var current = settings.get();
    var update = new SystemSettingsUpdateDTO();
    BeanUtils.copyProperties(current, update);
    update.setExpectedVersion(current.getVersion());
    update.getAiRuntime().setCompactionKeepRecentTokens(tokens);
    settings.update(update);
  }

  private void submit(Long threadId, Long agentId, String text) throws Exception {
    Long expectedHead =
        store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
    String body =
        mapper.writeValueAsString(
            Map.of(
                "expectedHeadEntryId", expectedHead.toString(),
                "agentId", agentId.toString(),
                "contents", List.of(Map.of("type", "TEXT", "text", text))));
    mvc.perform(
            post("/api/harness/threads/{threadId}/turns", threadId)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isOk());
  }

  private void compactIdle(Long threadId) throws Exception {
    Long expectedHead =
        store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
    String body = mapper.writeValueAsString(Map.of("expectedHeadEntryId", expectedHead.toString()));
    mvc.perform(
            post("/api/harness/threads/{threadId}/compact", threadId)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isAccepted());
  }

  private void enqueueNotification(Long threadId, String text) {
    store.transaction(
        tx -> {
          ThreadState thread = tx.threads().lock(threadId).orElseThrow();
          JobReceipt receipt =
              new JobReceipt(
                  Long.toString(tx.nextId()),
                  JobKind.SHELL,
                  JobStatus.COMPLETED,
                  "notification job",
                  "call-job-list",
                  null,
                  text,
                  null,
                  null,
                  JobSource.KK);
          NotificationCommandPayload payload =
              new NotificationCommandPayload(
                  new NotificationPayload(
                      UUID.randomUUID(), NotificationKind.JOB_RESULT, threadId, receipt, null));
          ThreadCommand command =
              new ThreadCommand(
                  thread.id(),
                  thread.nextCommandSequence(),
                  payload,
                  payload.notification().notificationId(),
                  ThreadCommandPayloadJsonCodec.requestHash(payload),
                  null,
                  null,
                  null,
                  tx.now());
          tx.commands().insert(List.of(command));
          ThreadLifecycleCoordinator.settleNotifications(tx, thread, List.of(command), tx.now());
          return null;
        });
  }

  private void assertAllRequestsContainHostContent(int count) {
    List<ProviderRequest> requests = gateway.requests();
    assertEquals(count, requests.size());
    for (int index = 0; index < count; index++) {
      String instruction = requests.get(index).systemInstruction();
      assertTrue(
          instruction.contains(RULE_MARKER),
          "missing rule in request " + index + ": " + instruction);
      assertTrue(
          instruction.contains(SKILL_MARKER),
          "missing skill in request " + index + ": " + instruction);
    }
  }

  private void assertLatestBaselineAfterCompaction(Long threadId) {
    List<Entry> history = history(threadId);
    int compactionIndex = -1;
    int baselineIndex = -1;
    SystemPayload baseline = null;
    for (int index = 0; index < history.size(); index++) {
      EntryPayload payload = history.get(index).payload();
      if (payload instanceof CompactionPayload) {
        compactionIndex = index;
      } else if (payload instanceof SystemPayload system && system.baseline()) {
        baselineIndex = index;
        baseline = system;
      }
    }
    assertTrue(compactionIndex >= 0, "compaction payload missing");
    assertTrue(baselineIndex > compactionIndex, "baseline must be rewritten after compaction");
    assertTrue(baseline.sections().get("6-host-rules").contains(RULE_MARKER));
    assertTrue(baseline.sections().get("4-skills").contains(SKILL_MARKER));
  }

  private boolean hasCompactionPayload(Long threadId) {
    return history(threadId).stream()
        .anyMatch(entry -> entry.payload() instanceof CompactionPayload);
  }

  private boolean isIdle(Long threadId) {
    return runtime.getThreadSnapshot(threadId).runtimeStatus() == ThreadRuntimeStatus.IDLE;
  }

  private boolean lastTurnCompleted(Long threadId) {
    EntryPayload payload = history(threadId).getLast().payload();
    return payload instanceof TurnEndPayload end && end.outcome() == TurnEndOutcome.COMPLETED;
  }

  private List<Entry> history(Long threadId) {
    return store.readSnapshot(
        tx ->
            tx.entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries());
  }

  private String describeHistory(Long threadId) {
    return history(threadId).stream()
        .map(
            entry -> {
              EntryPayload payload = entry.payload();
              if (payload instanceof TurnEndPayload end) {
                return "END(" + end.outcome() + "," + end.reason() + ")";
              }
              return payload.getClass().getSimpleName();
            })
        .toList()
        .toString();
  }

  private void await(BooleanSupplier condition, String description, Long threadId)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError(
        "timed out waiting for "
            + description
            + "; calls="
            + gateway.calls()
            + "; history="
            + describeHistory(threadId));
  }

  private void startDispatcher() {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 32);
    ExecutorService drain = Executors.newSingleThreadExecutor(threads("host-content-drain-"));
    ExecutorService workers =
        new ThreadPoolExecutor(
            3,
            3,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            threads("host-content-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("host-content-poll-"));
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
                WorkTargetType.THREAD, threadProcessor::process,
                WorkTargetType.TOOL, toolProcessor::process,
                BuiltinWorkType.MODEL, modelProcessor::process));
    dispatcher.start();
  }

  private static ProviderResponse toolCall(String id, String name, String argumentsJson) {
    return new ProviderResponse(
        null,
        null,
        List.of(new ProviderToolCall(id, name, argumentsJson)),
        GenerationStopReason.COMPLETE,
        usage(),
        null,
        null);
  }

  private static ProviderResponse text(String value) {
    return new ProviderResponse(
        value, null, List.of(), GenerationStopReason.COMPLETE, usage(), null, null);
  }

  private static ModelUsage usage() {
    return new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L);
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
    RecordingGateway recordingGateway() {
      return new RecordingGateway();
    }
  }

  static final class RecordingGateway extends SingleModelGateway {
    private final List<ProviderRequest> requests = new ArrayList<>();
    private final BlockingQueue<ProviderResponse> script = new LinkedBlockingQueue<>();

    void reset() {
      requests.clear();
      script.clear();
    }

    void script(ProviderResponse... responses) {
      synchronized (requests) {
        requests.clear();
      }
      script.clear();
      for (ProviderResponse response : responses) {
        script.add(response);
      }
    }

    int calls() {
      synchronized (requests) {
        return requests.size();
      }
    }

    List<ProviderRequest> requests() {
      synchronized (requests) {
        return List.copyOf(requests);
      }
    }

    @Override
    public Admission admit(Execution execution) {
      synchronized (requests) {
        requests.add(execution.request());
      }
      ProviderResponse response = script.poll();
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          if (response == null) {
            return new Failed(
                new ModelInvocationError(
                    ProviderErrorKind.INVALID_REQUEST, "no scripted host-content response"));
          }
          return new Succeeded(new ProviderCompletion(response));
        }

        @Override
        public void close() {}
      };
    }
  }
}
