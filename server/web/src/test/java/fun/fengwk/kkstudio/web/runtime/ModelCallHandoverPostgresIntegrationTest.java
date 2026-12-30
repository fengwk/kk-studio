package fun.fengwk.kkstudio.web.runtime;

import static fun.fengwk.kkstudio.web.WebTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import fun.fengwk.kkstudio.chatspace.ChatSpaceService;
import fun.fengwk.kkstudio.chatspace.ChatSpaceSessionCreation;
import fun.fengwk.kkstudio.chatspace.dto.ChatSpaceSessionCreateDTO;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinWorkType;
import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessorConfig;
import fun.fengwk.kkstudio.harness.runtime.execution.TestExecutionLifecycle;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ToolProcessor;
import fun.fengwk.kkstudio.harness.spi.RealtimeEventSink;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.HostAgentContext;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcherConfig;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessUserMessageContentDTO;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;
import fun.fengwk.kkstudio.platform.settings.dto.SystemSettingsUpdateDTO;
import fun.fengwk.kkstudio.web.WebAccountTestFixture;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/** 生产停机顺序、真实模型 HTTP 通道与 PostgreSQL：停机时仍在生成的调用由接手的节点重试，用户的回合照常完成。 */
@Import(ModelCallHandoverPostgresIntegrationTest.HostConfiguration.class)
@TestPropertySource(properties = "kk-studio.harness.runtime.drain-timeout=0s")
class ModelCallHandoverPostgresIntegrationTest extends WebPostgresTestSupport {
  private static final long WAIT_SECONDS = 30;

  @Autowired
  @Qualifier("harnessRuntimeLifecycle")
  private SmartLifecycle runtimeLifecycle;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private HarnessStore store;
  @Autowired private ThreadProcessor threads;
  @Autowired private ToolProcessor tools;
  @Autowired private ModelProcessor models;
  @Autowired private ModelProcessorConfig modelConfig;
  @Autowired private ModelGateway modelGateway;
  @Autowired private RealtimeEventSink realtimeEvents;
  @Autowired private Clock clock;
  @Autowired private ChatSpaceService spaces;
  @Autowired private ChatSpaceSessionCreation sessions;
  @Autowired private EnvironmentHostQueries hostQueries;
  @Autowired private SystemSettingsService settings;

  private final AtomicInteger requests = new AtomicInteger();
  private final CountDownLatch streaming = new CountDownLatch(1);
  private final CountDownLatch released = new CountDownLatch(1);
  private final List<ExecutorService> executors = new ArrayList<>();
  private HttpServer upstream;
  private Long ownerId;

  @BeforeEach
  void setUp() throws Exception {
    when(hostQueries.ready(any()))
        .thenAnswer(
            invocation -> Optional.of(new HostStamp(invocation.getArgument(0), UUID.randomUUID())));
    when(hostQueries.directory(any(), any(), any())).thenReturn(true);
    when(hostQueries.agentContext(any(), any(), any(), any(), eq(false), eq(false)))
        .thenReturn(HostAgentContext.EMPTY);
    var current = settings.get();
    var update = new SystemSettingsUpdateDTO();
    BeanUtils.copyProperties(current, update);
    update.setExpectedVersion(current.getVersion());
    update.getBackendNetwork().setAllowedPrivateDestinations("127.0.0.1");
    update.getAiRuntime().setRetryBackoffStrategy(InvocationRetryBackoffStrategy.FIXED);
    update.getAiRuntime().setRetryBaseDelayMillis(1L);
    update.getAiRuntime().setRetryMaxDelayMillis(1L);
    settings.update(update);

    upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    upstream.setExecutor(track(Executors.newVirtualThreadPerTaskExecutor()));
    upstream.createContext("/", this::respond);
    upstream.start();
    ownerId = WebAccountTestFixture.adminUserId(jdbc);
    jdbc.update(
        "update provider set base_url = ? where owner_user_id = ?",
        "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1",
        ownerId);
  }

  @AfterEach
  void tearDown() {
    released.countDown();
    executors.forEach(ExecutorService::shutdownNow);
    upstream.stop(0);
  }

  @Test
  void gracefulStopHandsTheRunningCallToAnotherNode() throws Exception {
    Long threadId;
    try (var node = startNode(models)) {
      threadId = startTurn();
      assertTrue(streaming.await(WAIT_SECONDS, TimeUnit.SECONDS), "model call did not start");
    }

    long startedAt = System.nanoTime();
    runtimeLifecycle.stop();
    Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

    // 移交后只等被中断的调用退出，不耗尽“自然结束 + 一个租约”的停机预算；返回时退出证明已经落库。
    assertTrue(elapsed.toSeconds() < 20, "stop took " + elapsed);
    assertEquals(
        List.of("STUDIO_EXITED"),
        jdbc.queryForList("select status from harness_execution_exit", String.class));
    assertEquals(
        "RUNNING",
        jdbc.queryForObject(
            "select status from builtin_model_invocation where thread_id = ?",
            String.class,
            threadId));

    ModelProcessor nextModels =
        new ModelProcessor(
            store,
            modelGateway,
            realtimeEvents,
            modelConfig,
            clock,
            track(Executors.newSingleThreadScheduledExecutor()),
            track(Executors.newVirtualThreadPerTaskExecutor()),
            track(Executors.newVirtualThreadPerTaskExecutor()),
            TestExecutionLifecycle.create(store, clock));
    try (var nextNode = startNode(nextModels)) {
      TurnEndPayload end = awaitTurnEnd(threadId);
      assertEquals(TurnEndOutcome.COMPLETED, end.outcome());
    }
    assertEquals(2, requests.get());
    assertEquals("final answer", answer(threadId));
  }

  /** 第一次请求只流出部分内容并保持连接；之后的请求给出完整回答。 */
  private void respond(HttpExchange exchange) throws IOException {
    exchange.getRequestBody().readAllBytes();
    exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, 0);
    var body = exchange.getResponseBody();
    if (requests.incrementAndGet() == 1) {
      body.write(chunk("partial", "null", ""));
      body.flush();
      streaming.countDown();
      try {
        released.await();
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
      }
    } else {
      body.write(
          chunk(
              "final answer",
              "\"stop\"",
              ",\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3}"));
      body.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
    }
    exchange.close();
  }

  private static byte[] chunk(String text, String finishReason, String suffix) {
    return ("data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
            + "\"delta\":{\"role\":\"assistant\",\"content\":\""
            + text
            + "\"},\"finish_reason\":"
            + finishReason
            + "}]"
            + suffix
            + "}\n\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private Long startTurn() {
    Long agentId =
        jdbc.queryForObject("select id from agent where name = 'default-assistant'", Long.class);
    Long environmentId = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        environmentId,
        ownerId,
        "handover-" + environmentId);
    var space = spaces.create(ownerId, "model call handover");
    return sessions
        .create(
            ownerId,
            space.id(),
            UUID.randomUUID(),
            new ChatSpaceSessionCreateDTO(
                "model call handover",
                null,
                environmentId,
                "/workspace",
                WorkspaceMode.EXISTING,
                agentId,
                List.of(new HarnessUserMessageContentDTO.TextDTO("hello"))))
        .threadId();
  }

  private HarnessWorkDispatcher startNode(ModelProcessor modelProcessor) {
    Duration poll = Duration.ofMillis(20);
    HarnessWorkDispatcher dispatcher =
        new HarnessWorkDispatcher(
            UUID.randomUUID(),
            store,
            new HarnessWorkDispatcherConfig(Duration.ofSeconds(30), poll, poll, 16),
            track(Executors.newSingleThreadExecutor()),
            track(Executors.newVirtualThreadPerTaskExecutor()),
            track(Executors.newSingleThreadScheduledExecutor()),
            Map.of(
                WorkTargetType.THREAD, threads::process,
                WorkTargetType.TOOL, tools::process,
                BuiltinWorkType.MODEL, modelProcessor::process));
    dispatcher.start();
    return dispatcher;
  }

  private TurnEndPayload awaitTurnEnd(Long threadId) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (System.nanoTime() < deadline) {
      if (history(threadId).getLast().payload() instanceof TurnEndPayload end) {
        return end;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("turn did not end; history=" + history(threadId));
  }

  private String answer(Long threadId) {
    return history(threadId).stream()
        .map(Entry::payload)
        .filter(MessagePayload.class::isInstance)
        .map(payload -> ((MessagePayload) payload).message())
        .filter(message -> message.role() == AgentMessageRole.ASSISTANT)
        .flatMap(message -> message.contents().stream())
        .map(content -> ((TextMessageContent) content).text())
        .collect(Collectors.joining());
  }

  private List<Entry> history(Long threadId) {
    return store.readSnapshot(
        tx ->
            tx.entries()
                .loadPath(tx.threads().find(threadId).orElseThrow().headEntryId())
                .entries());
  }

  private <T extends ExecutorService> T track(T executor) {
    executors.add(executor);
    return executor;
  }

  @Configuration(proxyBeanMethods = false)
  static class HostConfiguration {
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
}
