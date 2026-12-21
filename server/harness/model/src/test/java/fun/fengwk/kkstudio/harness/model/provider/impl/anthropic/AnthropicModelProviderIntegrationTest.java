package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderResponse;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpSseTransport;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 基于真实本地 HttpServer 与真 JdkHttpSseTransport 的端到端集成测试。 */
class AnthropicModelProviderIntegrationTest {

  private HttpServer server;
  private int port;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService scheduler;
  private HttpClient client;
  private JdkHttpSseTransport transport;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    port = server.getAddress().getPort();
    server.start();

    workerExecutor = Executors.newCachedThreadPool();
    scheduler = Executors.newSingleThreadScheduledExecutor();

    client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    transport = new JdkHttpSseTransport(client, scheduler);
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
    if (client != null) {
      client.shutdownNow();
    }
    if (workerExecutor != null) {
      workerExecutor.shutdownNow();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  void performsSuccessfulStreamingCallWithHeadersAndBodyVerification() throws Exception {
    AtomicReference<String> receivedAuthHeader = new AtomicReference<>();
    AtomicReference<String> receivedBearerHeader = new AtomicReference<>();
    AtomicReference<String> receivedVersionHeader = new AtomicReference<>();
    AtomicReference<String> receivedBetaHeader = new AtomicReference<>();
    AtomicReference<String> receivedPath = new AtomicReference<>();
    CountDownLatch serverReceivedLatch = new CountDownLatch(1);

    server.createContext(
        "/v1/messages",
        exchange -> {
          receivedAuthHeader.set(exchange.getRequestHeaders().getFirst("x-api-key"));
          receivedBearerHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
          receivedVersionHeader.set(exchange.getRequestHeaders().getFirst("anthropic-version"));
          receivedBetaHeader.set(exchange.getRequestHeaders().getFirst("anthropic-beta"));
          receivedPath.set(exchange.getRequestURI().getPath());
          serverReceivedLatch.countDown();

          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);

          try (OutputStream os = exchange.getResponseBody()) {
            os.write(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_e2e\",\"usage\":{\"input_tokens\":8,\"output_tokens\":1}}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hello World\"}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":5}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
          }
        });

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-e2e",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "sk-ant-test-key");
    AnthropicModelProvider modelProvider = (AnthropicModelProvider) adapter.create(descriptor);

    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-e2e",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());

    List<ProviderStreamEvent> events = new CopyOnWriteArrayList<>();
    AtomicReference<ProviderCompletion> completionRef = new AtomicReference<>();
    CountDownLatch completionLatch = new CountDownLatch(1);

    modelProvider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {
            events.add(event);
          }

          @Override
          public void onComplete(ProviderCompletion completion) {
            completionRef.set(completion);
            completionLatch.countDown();
          }

          @Override
          public void onError(ProviderException error) {}
        });

    assertTrue(serverReceivedLatch.await(5, TimeUnit.SECONDS), "server should receive request");
    assertEquals("sk-ant-test-key", receivedAuthHeader.get());
    assertEquals("Bearer sk-ant-test-key", receivedBearerHeader.get());
    assertEquals("2023-06-01", receivedVersionHeader.get());
    assertNull(receivedBetaHeader.get());
    assertEquals("/v1/messages", receivedPath.get());

    assertTrue(completionLatch.await(5, TimeUnit.SECONDS), "stream should complete");
    ProviderCompletion completion = completionRef.get();
    assertNotNull(completion);
    assertEquals("Hello World", completion.response().text());
    assertEquals(GenerationStopReason.COMPLETE, completion.response().stopReason());
    assertEquals(8, completion.response().usage().inputTokens());
    assertEquals(5, completion.response().usage().outputTokens());
  }

  /**
   * 测试意图：真实响应在 message_start 携带 JSON null 的 diagnostics（以及 null container/stop_details/
   * context_management），生产流式解析必须把 null 当作缺省字段并交付完整结果，而不是 INVALID_RESPONSE。
   */
  @Test
  void treatsNullDiagnosticsAsAbsentAndCompletes() throws Exception {
    byte[] stream;
    try (var fixture = getClass().getResourceAsStream("fixtures/diagnostics-null.sse")) {
      assertNotNull(fixture);
      stream = fixture.readAllBytes();
    }
    server.createContext(
        "/v1/messages",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(stream);
          }
        });

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-null-diagnostics",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));
    AnthropicModelProvider provider =
        (AnthropicModelProvider) new AnthropicProviderAdapter(transport, null).create(descriptor);
    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-null-diagnostics",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());

    ProviderResponse response = complete(provider, request).response();
    assertEquals("Hi!", response.text());
    assertEquals(GenerationStopReason.LENGTH, response.stopReason());
    assertEquals("standard", response.serviceTier());
    assertNull(response.requestId());
    assertEquals(137L, response.usage().inputTokens());
    assertEquals(16L, response.usage().outputTokens());
    assertEquals(0L, response.usage().cacheReadTokens());
    assertEquals(0L, response.usage().cacheWriteTokens());
    assertEquals(0L, response.usage().reasoningTokens());
  }

  @Test
  void mapsHttp401ToAuthenticationError() throws Exception {
    server.createContext(
        "/v1/messages",
        exchange -> {
          byte[] errorBody =
              "{\"error\":{\"type\":\"authentication_error\",\"code\":\"fake-provider-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"invalid api key fake-key-in-response\"}}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.getResponseHeaders().set("x-request-id", "fake-header-request-id");
          exchange.getResponseHeaders().set("cf-ray", "fake-header-cf-ray");
          exchange.sendResponseHeaders(401, errorBody.length);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(errorBody);
          }
        });

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-auth-err",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "invalid-key");
    AnthropicModelProvider modelProvider = (AnthropicModelProvider) adapter.create(descriptor);

    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-auth-err",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());

    AtomicReference<ProviderException> errorRef = new AtomicReference<>();
    CountDownLatch errorLatch = new CountDownLatch(1);

    modelProvider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onComplete(ProviderCompletion completion) {}

          @Override
          public void onError(ProviderException error) {
            errorRef.set(error);
            errorLatch.countDown();
          }
        });

    assertTrue(errorLatch.await(5, TimeUnit.SECONDS), "stream should report error");
    ProviderException error = errorRef.get();
    assertNotNull(error);
    assertEquals(ProviderErrorKind.AUTHENTICATION, error.kind());
    assertEquals("HTTP 401: " + AnthropicErrorMapper.MSG_AUTH, error.getMessage());
    assertFalse(error.getMessage().contains("fake-key-in-response"));
    assertFalse(error.getMessage().contains("fake-provider-code"));
    assertFalse(error.getMessage().contains("fake-request-id"));
    assertFalse(error.getMessage().contains("fake-cf-ray"));
    assertFalse(error.getMessage().contains("fake-header-request-id"));
    assertFalse(error.getMessage().contains("fake-header-cf-ray"));
    assertNull(error.providerErrorCode());
    assertNull(error.metadata().requestId());
    assertNull(error.metadata().cfRay());
  }

  @Test
  void handlesClientCancellationSilently() throws Exception {
    CountDownLatch clientReceivedEventLatch = new CountDownLatch(1);
    server.createContext(
        "/v1/messages",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);

          try (OutputStream os = exchange.getResponseBody()) {
            os.write(
                "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"usage\":{}}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"first\"}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();

            // 等待客户端收到第一个事件后发出取消
            clientReceivedEventLatch.await(5, TimeUnit.SECONDS);

            // 尝试再发第二个事件
            os.write(
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"second\"}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
          } catch (Exception ignored) {
            // 客户端连接断开属于预期行为
          }
        });

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-cancel",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "test-key");
    AnthropicModelProvider modelProvider = (AnthropicModelProvider) adapter.create(descriptor);

    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-cancel",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());

    List<ProviderStreamEvent> receivedEvents = new CopyOnWriteArrayList<>();

    modelProvider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {
            receivedEvents.add(event);
            // 取消即中断调用线程：传输器关闭连接并以 CANCELLED 静默返回。
            Thread.currentThread().interrupt();
            clientReceivedEventLatch.countDown();
          }

          @Override
          public void onComplete(ProviderCompletion completion) {}

          @Override
          public void onError(ProviderException error) {}
        });

    assertTrue(Thread.interrupted(), "cancellation must leave the interrupt flag for the caller");
    assertTrue(clientReceivedEventLatch.await(5, TimeUnit.SECONDS));
  }

  @Test
  void handlesEncodeErrorSynchronously() {
    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-err",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "test-key");
    AnthropicModelProvider modelProvider = (AnthropicModelProvider) adapter.create(descriptor);
    assertEquals(descriptor, modelProvider.descriptor());
    assertTrue(modelProvider.toString().contains("AnthropicModelProvider"));

    // 传入非法工具 schema 触发 encode 阶段失败
    ModelVariant badVariant = new ModelVariant("bad", null, PromptCacheRetention.NONE, null);
    ProviderToolDefinition invalidTool =
        new ProviderToolDefinition("bad_tool", "desc", "{invalid_json");
    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-err",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            badVariant,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(invalidTool),
            ProviderCacheControl.none());

    AtomicReference<ProviderException> caughtError = new AtomicReference<>();
    modelProvider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onComplete(ProviderCompletion completion) {}

          @Override
          public void onError(ProviderException error) {
            caughtError.set(error);
          }
        });

    assertNotNull(caughtError.get());
    assertEquals(ProviderErrorKind.INVALID_REQUEST, caughtError.get().kind());
  }

  @Test
  void handlesMalformedEventAndPrematureEof() throws Exception {
    CountDownLatch errorLatch = new CountDownLatch(1);
    AtomicReference<ProviderException> caughtError = new AtomicReference<>();

    server.createContext(
        "/v1/messages",
        exchange -> {
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write("event: message_start\ndata: {bad json\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
          }
        });

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-malformed",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));

    AnthropicModelProvider modelProvider =
        (AnthropicModelProvider) new AnthropicProviderAdapter(transport, null).create(descriptor);

    ProviderRequest request =
        new ProviderRequest(
            new ModelDescriptor(
                "anthropic-malformed",
                "claude-3-5-sonnet",
                "claude-3-5-sonnet",
                Set.of(ModelInputModality.TEXT),
                true,
                false,
                false,
                false),
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());

    modelProvider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onComplete(ProviderCompletion completion) {}

          @Override
          public void onError(ProviderException error) {
            caughtError.set(error);
            errorLatch.countDown();
          }
        });

    assertTrue(errorLatch.await(5, TimeUnit.SECONDS));
    assertNotNull(caughtError.get());
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, caughtError.get().kind());
  }

  /** 意图：本地 HTTP 捕获三轮真实编码，流响应的签名 replay 与工具结果经过编码器，增长超过 lookback 仍保留上轮端点。 */
  @Test
  void preservesCacheRequestBoundariesAcrossThreeHttpRounds() throws Exception {
    ObjectMapper mapper = JsonMapper.builder().build();
    List<JsonNode> received = new CopyOnWriteArrayList<>();
    byte[] toolResponse;
    byte[] textResponse;
    try (var tool = getClass().getResourceAsStream("fixtures/cache-boundary-tool.sse");
        var text = getClass().getResourceAsStream("fixtures/cache-boundary-text.sse")) {
      assertNotNull(tool);
      assertNotNull(text);
      toolResponse = tool.readAllBytes();
      textResponse = text.readAllBytes();
    }
    server.createContext(
        "/v1/messages",
        exchange -> {
          received.add(mapper.readTree(exchange.getRequestBody()));
          byte[] response = received.size() == 1 ? toolResponse : textResponse;
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(response);
          }
        });
    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "anthropic-cache",
            ProviderType.ANTHROPIC,
            "http://127.0.0.1:" + port + "/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));
    AnthropicModelProvider provider =
        (AnthropicModelProvider) new AnthropicProviderAdapter(transport, null).create(descriptor);
    ModelDescriptor model =
        new ModelDescriptor(
            "anthropic-cache",
            "claude-test",
            "claude-test",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    ProviderCacheControl cache = ProviderCacheControl.session(PromptCacheRetention.SHORT, "cache");
    List<ProviderMessage> history = new ArrayList<>();
    history.add(
        new ProviderMessage(ProviderMessageRole.USER, List.of(new ProviderTextBlock("first"))));
    List<ProviderToolDefinition> tools =
        List.of(new ProviderToolDefinition("calc", "calc", "{\"type\":\"object\"}"));
    ProviderCompletion first =
        complete(
            provider,
            new ProviderRequest(
                model,
                new ModelVariant("default", null, PromptCacheRetention.SHORT, null),
                1024,
                "system",
                history,
                tools,
                cache));
    history.add(new ProviderMessage(ProviderMessageRole.ASSISTANT, first.response().blocks()));
    history.add(
        new ProviderMessage(
            ProviderMessageRole.TOOL,
            List.of(
                new ProviderToolResultBlock(
                    first.response().toolCalls().getFirst().id(),
                    "calc",
                    List.of(new ProviderTextBlock("result")),
                    false,
                    "{}"))));
    List<ProviderContentBlock> growth = new ArrayList<>();
    for (int i = 0; i < 25; i++) {
      growth.add(new ProviderTextBlock("growth-" + i));
    }
    history.add(new ProviderMessage(ProviderMessageRole.USER, growth));
    ProviderCompletion second =
        complete(
            provider,
            new ProviderRequest(
                model,
                new ModelVariant("default", null, PromptCacheRetention.SHORT, null),
                1024,
                "system",
                history,
                tools,
                cache));
    history.add(new ProviderMessage(ProviderMessageRole.ASSISTANT, second.response().blocks()));
    history.add(
        new ProviderMessage(ProviderMessageRole.USER, List.of(new ProviderTextBlock("third"))));
    complete(
        provider,
        new ProviderRequest(
            model,
            new ModelVariant("default", null, PromptCacheRetention.SHORT, null),
            1024,
            "system",
            history,
            tools,
            cache));
    assertEquals(3, received.size());
    assertEquals(3, markerCount(received.get(0)));
    assertEquals(3, markerCount(received.get(1)));
    assertEquals(3, markerCount(received.get(2)));
    JsonNode roundTwo = received.get(1).path("messages");
    assertFalse(roundTwo.get(0).path("content").get(0).has("cache_control"));
    assertTrue(roundTwo.get(3).path("content").get(24).has("cache_control"));
    assertEquals(
        "fixture-signature", roundTwo.get(1).path("content").get(0).path("signature").asString(""));
    assertFalse(roundTwo.get(1).path("content").get(0).has("cache_control"));
    JsonNode roundThree = received.get(2).path("messages");
    assertFalse(roundThree.get(0).path("content").get(0).has("cache_control"));
    assertFalse(roundThree.get(3).path("content").get(24).has("cache_control"));
    assertTrue(roundThree.get(5).path("content").get(0).has("cache_control"));
    assertEquals(roundTwo.get(1).path("content"), roundThree.get(1).path("content"));
  }

  private static ProviderCompletion complete(
      AnthropicModelProvider provider, ProviderRequest request) throws InterruptedException {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<ProviderCompletion> completion = new AtomicReference<>();
    AtomicReference<ProviderException> failure = new AtomicReference<>();
    provider.stream(
        request,
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onComplete(ProviderCompletion value) {
            completion.set(value);
            done.countDown();
          }

          @Override
          public void onError(ProviderException error) {
            failure.set(error);
            done.countDown();
          }
        });
    assertTrue(done.await(5, TimeUnit.SECONDS), "local stream must terminate");
    assertNull(failure.get());
    assertNotNull(completion.get());
    return completion.get();
  }

  private static int markerCount(JsonNode node) {
    int count = node.has("cache_control") ? 1 : 0;
    for (JsonNode child : node) {
      count += markerCount(child);
    }
    return count;
  }
}
