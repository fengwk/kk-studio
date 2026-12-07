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
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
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
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.web.StudioAccountFilter;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import java.util.function.Consumer;

/**
 * Production admission regression for revoking an accepted, not-yet-consumed STOPPED compaction.
 */
@Import({
  StoppedCompactionRevocationPostgresIntegrationTest.GatewayConfiguration.class,
  StoppedCompactionRevocationPostgresIntegrationTest.CapabilityConfiguration.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class StoppedCompactionRevocationPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final String ORIGIN = "http://localhost";
  private static final long AWAIT_SECONDS = 60;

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

  private MockMvc mvc;
  private Cookie actorCookie;
  private UUID actorId;
  private UUID agentId;
  private UUID environmentId;
  private HarnessWorkDispatcher dispatcher;
  private final List<ExecutorService> executors = new ArrayList<>();

  @BeforeEach
  void setUp() {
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

  @Test
  void revocationUsesOpenStoppedCompactionIdentityFromProductionAdmission() throws Exception {
    var space = chatSpaces.create(actorId, "stopped compaction revocation " + UUID.randomUUID());
    chatSpaceShares.share(actorId, space.id(), AssetKind.ENVIRONMENT, environmentId);
    chatSpaceShares.share(actorId, space.id(), AssetKind.AGENT, agentId);
    var session =
        sessionCreation.create(
            actorId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "stopped compaction", null, environmentId, "/workspace", agentId, null));
    UUID threadId = session.threadId();

    startDispatcher(null);
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 1, "first production turn");
    submitTurn(threadId, "word ".repeat(8_000));
    await(() -> closedInputTurns(threadId) == 2, "second production turn");
    dispatcher.stop();
    dispatcher = null;

    runtime.stop(new StopCommand(threadId, UUID.randomUUID(), threadVersion(threadId)));
    assertEquals(ThreadExecutionControl.STOPPED, threadStateControl(threadId));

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
      UUID expectedHeadEntryId = threadHead(threadId);
      mvc.perform(
              post("/api/harness/threads/{threadId}/compact", threadId)
                  .cookie(actorCookie)
                  .header("Origin", ORIGIN)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      mapper.writeValueAsString(
                          Map.of("expectedHeadEntryId", expectedHeadEntryId.toString()))))
          .andExpect(status().isAccepted());

      assertTrue(compactionClaimed.await(AWAIT_SECONDS, TimeUnit.SECONDS));
      TurnStartPayload compactionStart = openCompactionStart(threadId);
      assertTrue(
          compactionStart.identity() != null, "HTTP-admitted maintenance turn freezes identity");
      assertEquals(TurnStartReason.COMPACTION, compactionStart.reason());
      assertEquals(expectedHeadEntryId, compactionStart.identity().acceptedHeadEntryId());

      runtime.stopRevokedTurns(List.of(threadId), identity -> actorId.equals(identity.actorId()));

      TurnEndPayload revokedEnd = compactionEnd(threadId);
      assertEquals(TurnEndOutcome.STOPPED, revokedEnd.outcome());
      assertEquals(TurnEndReason.ACCESS_REVOKED, revokedEnd.reason());
      assertEquals(ThreadExecutionControl.STOPPED, threadStateControl(threadId));
    } finally {
      allowThreadProcessor.countDown();
    }
  }

  private void submitTurn(UUID threadId, String text) throws Exception {
    mvc.perform(
            post("/api/harness/threads/{threadId}/turns", threadId)
                .cookie(actorCookie)
                .header("Origin", ORIGIN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    mapper.writeValueAsString(
                        Map.of(
                            "expectedHeadEntryId", threadHead(threadId).toString(),
                            "agentId", agentId.toString(),
                            "contents", List.of(Map.of("type", "TEXT", "text", text))))))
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

  private long closedInputTurns(UUID threadId) {
    return store.readSnapshot(
        tx ->
            tx
                .entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries()
                .stream()
                .filter(entry -> entry.payload() instanceof TurnEndPayload)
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

  private TurnEndPayload compactionEnd(UUID threadId) {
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
                .findFirst()
                .orElseThrow());
  }

  private UUID threadHead(UUID threadId) {
    return store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().headEntryId());
  }

  private long threadVersion(UUID threadId) {
    return store.readSnapshot(tx -> tx.threads().find(threadId).orElseThrow().version());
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
                              null,
                              "{}")));
                }

                @Override
                public void close() {}
              });
    }
  }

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
}
