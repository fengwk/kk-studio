package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.ChatSpaceShares;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.store.testing.SingleModelGateway;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionHandle;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionListener;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityExecutionRequest;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityIds;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityResult;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTerminationCause;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.model.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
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
 * PostgreSQL regressions for automatic compaction through the authenticated ChatSpace submission
 * path.
 */
@Import({
  AutomaticCompactionPostgresIntegrationTest.GatewayConfiguration.class,
  AutomaticCompactionPostgresIntegrationTest.CapabilityConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class AutomaticCompactionPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final String CWD = "/workspace";
  private static final long AWAIT_SECONDS = 8;

  @Autowired private WebApplicationContext context;
  @Autowired private StudioAccountFilter accountFilter;
  @Autowired private ObjectMapper mapper;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ChatSpaceService chatSpaces;
  @Autowired private ChatSpaceSessionCreation sessionCreation;
  @Autowired private StudioAccountService accounts;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threadProcessor;
  @Autowired private ToolProcessor toolProcessor;
  @Autowired private ProgrammableModelGateway gateway;
  @Autowired private ChatSpaceShares chatSpaceShares;
  @Autowired private ModelProcessor modelProcessor;
  @Autowired private SystemSettingsService settings;

  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID actorId;
  private UUID agentId;
  private UUID environmentId;
  private HarnessWorkDispatcher dispatcher;
  private final List<ExecutorService> executors = new ArrayList<>();

  @BeforeEach
  void setUp() {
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
        "insert into environment (id, owner_user_id, name, daemon_config) values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        actorId,
        "automatic-compaction-" + environmentId);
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

  @Test
  void thresholdCompactionCreatesSummaryChildBranchWithFrozenOwnerIdentity() throws Exception {
    CreatedThread thread = createThread();
    seedCompactionHistory(thread);

    ProgrammableModelGateway.Gate summary = gateway.succeedWithBlocked("compaction summary");
    gateway.succeedWith("post-compaction answer");
    UUID triggeringTurn = submit(thread, "word ".repeat(9_000));
    startDispatcher();
    try {
      await(
          () -> hasCompactionStart(thread.threadId()),
          "threshold compaction start",
          thread.threadId());
      assertTrue(summary.awaitStarted(), () -> describeTreeHistory(thread.threadId()));
      assertEquals(
          1, queuedCommands(thread.threadId()), "threshold planning must not consume the input");
    } finally {
      summary.release();
    }
    await(
        () -> hasCompletedSummary(thread.threadId()), "threshold summary child", thread.threadId());
    assertCompactionSummary(thread.threadId(), CompactionTrigger.THRESHOLD, triggeringTurn);
    assertRecoveryCompleted(thread.threadId(), 4);
  }

  @Test
  void contextOverflowRecoversWithACompactionChild() throws Exception {
    CreatedThread thread = createThread();
    seedCompactionHistory(thread);

    gateway.failWith(ProviderErrorKind.CONTEXT_LIMIT);
    ProgrammableModelGateway.Gate summary = gateway.succeedWithBlocked("overflow summary");
    gateway.succeedWith("recovered answer");
    UUID triggeringTurn = submit(thread, "cause a provider-side context overflow");
    startDispatcher();
    try {
      await(
          () -> hasCompactionStart(thread.threadId()),
          "overflow compaction start",
          thread.threadId());
      assertTrue(summary.awaitStarted(), () -> describeTreeHistory(thread.threadId()));
    } finally {
      summary.release();
    }
    await(
        () -> hasCompletedSummary(thread.threadId()), "overflow summary child", thread.threadId());
    assertCompactionSummary(thread.threadId(), CompactionTrigger.OVERFLOW, triggeringTurn);
    assertRecoveryCompleted(thread.threadId(), 5);
  }

  private void seedCompactionHistory(CreatedThread thread) throws Exception {
    gateway.succeedWith("first history answer");
    submit(thread, "word ".repeat(8_000));
    startDispatcher();
    await(() -> closedTurnCount(thread.threadId()) >= 1, "first history turn", thread.threadId());

    gateway.succeedWith("second history answer");
    submit(thread, "word ".repeat(8_000));
    await(() -> closedTurnCount(thread.threadId()) >= 2, "second history turn", thread.threadId());
    dispatcher.stop();
    dispatcher = null;
  }

  private CreatedThread createThread() throws Exception {
    var space = chatSpaces.create(actorId, "automatic compaction " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    var result =
        sessionCreation.create(
            actorId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "automatic compaction", null, environmentId, CWD, agentId, null));
    return new CreatedThread(space.id(), result.sessionId(), result.threadId());
  }

  private UUID submit(CreatedThread thread, String text) throws Exception {
    UUID expectedHead = threadHead(thread.threadId());
    String body =
        mapper.writeValueAsString(
            Map.of(
                "expectedHeadEntryId", expectedHead.toString(),
                "agentId", agentId.toString(),
                "contents", List.of(Map.of("type", "TEXT", "text", text))));
    var result =
        mvc.perform(
                post("/api/harness/threads/{threadId}/turns", thread.threadId())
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

  private void startDispatcher() {
    Duration lease = Duration.ofSeconds(30);
    HarnessWorkDispatcherConfig config =
        new HarnessWorkDispatcherConfig(lease, Duration.ofMillis(20), Duration.ofMillis(20), 32);
    ExecutorService drain =
        Executors.newSingleThreadExecutor(threads("automatic-compaction-drain-"));
    ExecutorService workers =
        new ThreadPoolExecutor(
            3,
            3,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(32),
            threads("automatic-compaction-worker-"),
            new ThreadPoolExecutor.AbortPolicy());
    ScheduledExecutorService poll =
        Executors.newSingleThreadScheduledExecutor(threads("automatic-compaction-poll-"));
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

  private int closedTurnCount(UUID threadId) {
    return store.readSnapshot(
        tx ->
            (int)
                tx
                    .entries()
                    .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                    .entries()
                    .stream()
                    .filter(entry -> entry.payload() instanceof TurnEndPayload)
                    .count());
  }

  private boolean hasCompactionStart(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .anyMatch(
                    entry ->
                        entry.payload() instanceof TurnStartPayload start
                            && start.reason() == TurnStartReason.COMPACTION));
  }

  private boolean hasSummaryChild(UUID threadId) {
    return store.readSnapshot(tx -> !tx.threads().listChildren(threadId).isEmpty());
  }

  private boolean hasCompletedSummary(UUID threadId) {
    return hasSummaryChild(threadId)
        && store.readSnapshot(
            tx ->
                tx
                    .entries()
                    .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                    .entries()
                    .stream()
                    .anyMatch(entry -> entry.payload() instanceof CompactionPayload));
  }

  private void assertRecoveryCompleted(UUID threadId, int expectedClosedTurns)
      throws InterruptedException {
    await(
        () -> closedTurnCount(threadId) >= expectedClosedTurns,
        "recovered conversation turn",
        threadId);
    var payload =
        store.readSnapshot(
            tx ->
                tx.entries()
                    .find(tx.threads().find(threadId).orElseThrow().headEntryId())
                    .orElseThrow()
                    .payload());
    assertEquals(TurnEndOutcome.COMPLETED, ((TurnEndPayload) payload).outcome());
    assertEquals(expectedClosedTurns, closedTurnCount(threadId));
    assertEquals(0, queuedCommands(threadId));
  }

  private void assertCompactionSummary(
      UUID threadId, CompactionTrigger trigger, UUID triggeringTurn) {
    List<Entry> entries =
        store.readSnapshot(
            tx ->
                tx.entries()
                    .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                    .entries());
    TurnStartPayload start =
        entries.stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .filter(value -> value.reason() == TurnStartReason.COMPACTION)
            .findFirst()
            .orElseThrow();
    assertEquals(trigger, start.compaction().trigger());
    assertEquals(triggeringTurn, start.identity().turnId());
    assertTrue(hasSummaryChild(threadId));
    assertTrue(entries.stream().anyMatch(entry -> entry.payload() instanceof CompactionPayload));
    assertCompactionChildInheritsIdentity(threadId, start.identity());
  }

  private void assertCompactionChildInheritsIdentity(UUID parentThreadId, TurnIdentity identity) {
    assertTrue(identity != null, "the accepted owner turn must carry its frozen identity");
    UUID childThreadId =
        store.readSnapshot(tx -> tx.threads().listChildren(parentThreadId).getFirst().id());
    List<Entry> childEntries =
        store.readSnapshot(
            tx ->
                tx.entries()
                    .loadPath(tx.threads().find(childThreadId).orElseThrow().headEntryId())
                    .entries());
    TurnStartPayload branchStart =
        childEntries.stream()
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .filter(value -> value.reason() == TurnStartReason.COMPACTION_BRANCH_INPUT)
            .findFirst()
            .orElseThrow();
    assertEquals(
        identity, branchStart.identity(), "summary child uses the exact frozen owner identity");
  }

  private UUID threadHead(UUID threadId) {
    return store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
  }

  private int queuedCommands(UUID threadId) {
    return store.transaction(
        tx -> {
          tx.threads().lock(threadId);
          return tx.commands().loadQueued(threadId).size();
        });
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

  private String describeTreeHistory(UUID threadId) {
    var children = store.readSnapshot(tx -> tx.threads().listChildren(threadId));
    return "summary child did not reach its model boundary; owner="
        + describeHistory(threadId)
        + "; children="
        + children.stream().map(child -> describeHistory(child.id())).toList();
  }

  private String describeHistory(UUID threadId) {
    return store.readSnapshot(
        tx -> {
          UUID head = tx.threads().find(threadId).orElseThrow().headEntryId();
          return tx.entries().loadPath(head).entries().stream()
              .map(
                  entry -> {
                    Object payload = entry.payload();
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
        });
  }

  private static ThreadFactory threads(String prefix) {
    AtomicInteger counter = new AtomicInteger();
    return task -> {
      Thread thread = new Thread(task, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  private record CreatedThread(UUID spaceId, UUID sessionId, UUID threadId) {}

  private static final class CompletedCapability implements EnvironmentCapabilityExecutionHandle {
    @Override
    public void cancel() {}

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public void terminate(EnvironmentCapabilityTerminationCause cause) {}

    @Override
    public Duration terminalDeliveryGrace() {
      return Duration.ZERO;
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class CapabilityConfiguration {
    @Bean
    @Primary
    EnvironmentCapabilityTransport controlledEnvironmentCapabilities() {
      return new EnvironmentCapabilityTransport() {
        @Override
        public EnvironmentCapabilityExecutionHandle invoke(
            EnvironmentId environmentId,
            EnvironmentCapabilityExecutionRequest request,
            EnvironmentCapabilityExecutionListener listener) {
          String details =
              EnvironmentCapabilityIds.FS_READ.equals(request.descriptor().id())
                  ? "{\"kind\":\"directory\",\"entries\":[]}"
                  : "{\"skills\":[],\"rules\":[],\"missingSkillNames\":[]}";
          listener.onComplete(
              new EnvironmentCapabilityResult(request.call().id(), List.of(), false, details));
          return new CompletedCapability();
        }

        @Override
        public EnvironmentCapabilityExecutionHandle attach(
            EnvironmentId environmentId,
            UUID invocationId,
            EnvironmentCapabilityExecutionListener listener) {
          throw new UnsupportedOperationException("test does not recover capability executions");
        }
      };
    }
  }

  @Configuration(proxyBeanMethods = false)
  static class GatewayConfiguration {
    @Bean
    @Primary
    ProgrammableModelGateway programmableModelGateway() {
      return new ProgrammableModelGateway();
    }
  }

  static final class ProgrammableModelGateway extends SingleModelGateway {
    private final BlockingQueue<ScriptedOutcome> outcomes = new LinkedBlockingQueue<>();

    void succeedWith(String text) {
      outcomes.add(new ScriptedOutcome(success(text), null));
    }

    Gate succeedWithBlocked(String text) {
      Gate gate = new Gate();
      outcomes.add(new ScriptedOutcome(success(text), gate));
      return gate;
    }

    private ModelGateway.Outcome success(String text) {
      return new ModelGateway.Succeeded(
          new ProviderCompletion(
              new ProviderResponse(
                  text,
                  null,
                  List.of(),
                  GenerationStopReason.COMPLETE,
                  new ModelUsage(8, 2, 0, 0, Map.of(), 0L, 10L),
                  null,
                  null,
                  "{}")));
    }

    void failWith(ProviderErrorKind kind) {
      outcomes.add(
          new ScriptedOutcome(
              new ModelGateway.Failed(new ModelInvocationError(kind, "scripted context overflow")),
              null));
    }

    private record ScriptedOutcome(ModelGateway.Outcome outcome, Gate gate) {}

    static final class Gate {
      private final CountDownLatch started = new CountDownLatch(1);
      private final CountDownLatch release = new CountDownLatch(1);

      boolean awaitStarted() throws InterruptedException {
        return started.await(AWAIT_SECONDS, TimeUnit.SECONDS);
      }

      void release() {
        release.countDown();
      }
    }

    @Override
    public Admission admit(Execution execution) {
      return new Admitted() {
        @Override
        public Outcome run(Sink sink) {
          try {
            ScriptedOutcome scripted = outcomes.poll(AWAIT_SECONDS, TimeUnit.SECONDS);
            if (scripted == null) {
              return new Failed(
                  new ModelInvocationError(
                      ProviderErrorKind.INVALID_RESPONSE, "no scripted model outcome"));
            }
            if (scripted.gate() != null) {
              scripted.gate().started.countDown();
              if (!scripted.gate().release.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                return new Failed(
                    new ModelInvocationError(
                        ProviderErrorKind.CANCELLED, "scripted response gate timed out"));
              }
            }
            return scripted.outcome();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Failed(new ModelInvocationError(ProviderErrorKind.CANCELLED, "interrupted"));
          }
        }

        @Override
        public void close() {}
      };
    }
  }
}
