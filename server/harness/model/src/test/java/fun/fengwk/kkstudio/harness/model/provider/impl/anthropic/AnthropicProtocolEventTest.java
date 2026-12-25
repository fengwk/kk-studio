package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderProtocolEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ScriptedSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpRequestSender;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.ServerSentEvent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 验证 transport 每一条 SSE 帧的原生 exactly-once 回调：事件名推导、回调顺序、cancel/terminal 后的静默，以及原生 payload 不进入
 * normalized 可观测面。
 */
class AnthropicProtocolEventTest {

  private static final String MESSAGES_URI = "https://api.anthropic.com/v1/messages";

  private HttpClient client;
  private ExecutorService exec;
  private ScheduledExecutorService sched;
  private ProviderDescriptor descriptor;
  private ProviderRequest request;

  @BeforeEach
  void setUp() {
    descriptor =
        new ProviderDescriptor(
            "anthropic-protocol-event",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));
    ModelDescriptor model =
        new ModelDescriptor(
            "anthropic-protocol-event",
            "claude-3-5-sonnet",
            "claude-3-5-sonnet",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    request =
        new ProviderRequest(
            model,
            new ModelVariant("default", null, PromptCacheRetention.NONE, null),
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("hi")))),
            List.of(),
            ProviderCacheControl.none());
    client = HttpClient.newHttpClient();
    exec = Executors.newSingleThreadExecutor();
    sched = Executors.newSingleThreadScheduledExecutor();
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.shutdownNow();
    }
    if (exec != null) {
      exec.shutdownNow();
    }
    if (sched != null) {
      sched.shutdownNow();
    }
  }

  /** 测试意图：每条帧恰好一次原生回调且先于同帧 normalized/error 回调，原生 payload 不进入 normalized 可观测面。 */
  @Test
  void emitsExactlyOneProtocolEventPerFrameBeforeNormalizedCallbacks() {
    RecordingHandler handler = new RecordingHandler();
    stream(
        handler,
        new ServerSentEvent(
            "message_start",
            "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":7}}}"),
        new ServerSentEvent("ping", "{\"type\":\"ping\"}"),
        new ServerSentEvent(
            "content_block_start",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"),
        new ServerSentEvent(
            "content_block_delta",
            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Hi\"}}"),
        new ServerSentEvent("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"),
        new ServerSentEvent(
            "future_event", "{\"type\":\"future_event\",\"probe\":\"opaque-marker\"}"),
        new ServerSentEvent(null, "{\"type\":\"extra_unknown\",\"probe\":\"opaque-marker\"}"),
        new ServerSentEvent(null, "[DONE]"),
        new ServerSentEvent(null, ""),
        new ServerSentEvent(
            "message_delta",
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}"),
        new ServerSentEvent("message_stop", "{\"type\":\"message_stop\"}"));

    assertEquals(
        List.of(
            "message_start",
            "ping",
            "content_block_start",
            "content_block_delta",
            "content_block_stop",
            "future_event",
            "extra_unknown",
            "done",
            "anthropic.message.event",
            "message_delta",
            "message_stop"),
        handler.protocolEvents.stream().map(ProviderProtocolEvent::eventType).toList());

    // 同帧内原生回调必须先于 normalized 回调
    int protocolIndex = handler.ordered.indexOf("protocol:content_block_delta");
    int normalizedIndex = handler.ordered.indexOf("event:TextDelta");
    assertFalse(protocolIndex < 0 || normalizedIndex < 0, handler.ordered.toString());
    assertFalse(normalizedIndex < protocolIndex, handler.ordered.toString());

    // blank data 与 [DONE] 原样保留
    assertEquals("", handler.protocolEvents.get(8).data());
    assertEquals("[DONE]", handler.protocolEvents.get(7).data());

    // normalized 语义不变
    assertNotNull(handler.completion.get());
    assertEquals("Hi", handler.completion.get().response().text());

    // 原生 payload 不进入 normalized event、ProviderResponse 或事件 toString
    assertFalse(handler.protocolEvents.get(5).toString().contains("opaque-marker"));
    assertFalse(handler.normalizedEvents.toString().contains("opaque-marker"));
    assertFalse(handler.completion.get().response().toString().contains("opaque-marker"));
  }

  /** 测试意图：error 帧先原生回调再按现有语义映射为终止错误，终止后不再回调。 */
  @Test
  void emitsProtocolEventBeforeTerminalErrorAndStaysSilentAfterwards() {
    RecordingHandler handler = new RecordingHandler();
    // 终态之后的帧不再被读取。
    stream(
        handler,
        new ServerSentEvent(
            "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}"),
        new ServerSentEvent(
            "error",
            "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"boom\"}}"),
        new ServerSentEvent("message_stop", "{\"type\":\"message_stop\"}"));

    // 原生回调先于 error 终态，且每条帧恰好一次
    assertEquals(List.of("protocol:message_start", "protocol:error", "error"), handler.ordered);
    assertNotNull(handler.error.get());
    assertEquals(ProviderErrorKind.TRANSIENT, handler.error.get().kind());

    assertEquals(2, handler.protocolEvents.size());
  }

  /** 测试意图：未知 block 的不可组装 delta 必须先完成该帧的原生协议回调，再以 INVALID_RESPONSE 终止；绝不静默吞帧或猜测性合并。 */
  @Test
  void emitsProtocolEventBeforeExplicitFailureForUnassemblableDelta() {
    RecordingHandler handler = new RecordingHandler();
    // 终态之后的帧不再被读取。
    stream(
        handler,
        new ServerSentEvent(
            "message_start", "{\"type\":\"message_start\",\"message\":{\"usage\":{}}}"),
        new ServerSentEvent(
            "content_block_start",
            "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"server_tool_use\",\"id\":\"srv_1\",\"name\":\"web_search\"}}"),
        new ServerSentEvent(
            "content_block_delta",
            "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"unknown_delta\",\"probe\":\"raw-marker\"}}"),
        new ServerSentEvent("message_stop", "{\"type\":\"message_stop\"}"));

    assertEquals(
        List.of(
            "protocol:message_start",
            "protocol:content_block_start",
            "protocol:content_block_delta",
            "error"),
        handler.ordered);
    assertNotNull(handler.error.get());
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, handler.error.get().kind());
    assertTrue(
        handler.error.get().getMessage().contains("unsupported delta type for native block"));
    assertNull(handler.completion.get());

    // terminal 之后不再派发原生回调
    assertEquals(3, handler.protocolEvents.size());
  }

  /** 真实 transport 端到端：每个解析出的 SSE 帧恰好一次原生回调，comment/无 data 帧不产生回调。 */
  /** 测试意图：真实 transport 下每个解析出的 SSE 帧恰好一次原生回调，comment 与无 data 帧不产生回调。 */
  @Test
  void deliversExactlyOneProtocolEventPerTransportFrame() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/messages", exchange -> respondSse(exchange, SSE_BODY));
    server.start();
    try {
      ProviderDescriptor localDescriptor =
          new ProviderDescriptor(
              "anthropic-protocol-event",
              ProviderType.ANTHROPIC,
              "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
              new ModelCallTimeoutPolicy(Duration.ofSeconds(5), Duration.ofSeconds(3)));
      RecordingHandler handler = new RecordingHandler();
      HttpSseTransport transport = new HttpSseTransport(new JdkHttpRequestSender(client), sched);
      AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "key");
      adapter.create(localDescriptor).stream(request, handler);

      assertTrue(handler.await(5, TimeUnit.SECONDS), "stream must terminate");
      assertEquals(
          List.of(
              "message_start",
              "ping",
              "content_block_start",
              "content_block_stop",
              "future_event",
              "done",
              "anthropic.message.event",
              "message_delta",
              "message_stop"),
          handler.protocolEvents.stream().map(ProviderProtocolEvent::eventType).toList());
      assertNotNull(handler.completion.get());
      assertEquals("Hi", handler.completion.get().response().text());
    } finally {
      server.stop(0);
    }
  }

  private static void respondSse(HttpExchange exchange, String body) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, 0);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(body.getBytes(StandardCharsets.UTF_8));
      os.flush();
    }
  }

  /** 线缆形态：comment 行、无 data 帧不产生原生事件，空 data 帧与 [DONE] 哨兵必须原样回调。 */
  private static final String SSE_BODY =
      """
      : keep-alive

      event: message_start
      data: {"type":"message_start","message":{"usage":{"input_tokens":1}}}

      event: ping
      data: {"type":"ping"}

      event: content_block_start
      data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Hi"}}

      event: content_block_stop
      data: {"type":"content_block_stop","index":0}

      event: future_event
      data: {"type":"future_event","probe":"opaque-marker"}

      data: [DONE]

      data:

      event: message_delta
      data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":1}}

      event: message_stop
      data: {"type":"message_stop"}

      """;

  /** 事件名推导：非空 SSE name 优先，其次 [DONE] 哨兵，其次 JSON type，最后稳定默认名；payload 始终原样保留。 */
  /** 测试意图：事件名推导优先级（SSE name → [DONE] → JSON type → 稳定默认名）并原样保留 payload。 */
  @Test
  void derivesProtocolEventNameAndKeepsPayloadVerbatim() {
    assertEquals("message_start", protocolEvent("message_start", "{}").eventType());
    assertEquals("ping", protocolEvent("ping", "[DONE]").eventType());
    assertEquals("done", protocolEvent(null, "[DONE]").eventType());
    assertEquals("done", protocolEvent("  ", " [DONE] ").eventType());
    assertEquals(
        "content_block_delta",
        protocolEvent(null, "{\"type\":\"content_block_delta\",\"index\":0}").eventType());
    assertEquals("anthropic.message.event", protocolEvent(null, "not-json").eventType());
    assertEquals("anthropic.message.event", protocolEvent(null, "{\"foo\":1}").eventType());
    assertEquals("anthropic.message.event", protocolEvent(null, "{\"type\":\"  \"}").eventType());
    assertEquals("anthropic.message.event", protocolEvent(null, "").eventType());
    assertEquals("", protocolEvent(null, "").data());
    assertEquals("[DONE]", protocolEvent(null, "[DONE]").data());
  }

  /** SSE payload 中的超范围数字与畸形 JSON 一样推导为默认事件名。 */
  @Test
  void outOfRangePayloadNumbersFallBackLikeMalformedJson() {
    ProviderProtocolEvent malformed = protocolEvent(null, "{\"type\":");
    for (String literal : new String[] {"1e99999999999", "-1e-99999999999"}) {
      ProviderProtocolEvent error = protocolEvent(null, "{\"type\":" + literal + "}");
      assertEquals(malformed.getClass(), error.getClass());
      assertEquals(malformed.eventType(), error.eventType());
      assertEquals("{\"type\":" + literal + "}", error.data());
      assertEquals("anthropic.message.event", error.eventType());
    }
  }

  private static ProviderProtocolEvent protocolEvent(String eventName, String data) {
    return AnthropicModelProvider.toProtocolEvent(new ServerSentEvent(eventName, data));
  }

  /** 以脚本化 transport 按序交付 {@code frames} 后结束流。 */
  private void stream(RecordingHandler handler, ServerSentEvent... frames) {
    new AnthropicModelProvider(
            ScriptedSseTransport.events(frames), descriptor, "key", URI.create(MESSAGES_URI))
        .stream(request, handler);
  }

  private static final class RecordingHandler implements ProviderStreamHandler {

    final List<ProviderProtocolEvent> protocolEvents =
        Collections.synchronizedList(new ArrayList<>());
    final List<ProviderStreamEvent> normalizedEvents =
        Collections.synchronizedList(new ArrayList<>());
    final List<String> ordered = Collections.synchronizedList(new ArrayList<>());
    final AtomicReference<ProviderCompletion> completion = new AtomicReference<>();
    final AtomicReference<ProviderException> error = new AtomicReference<>();
    private final CountDownLatch terminal = new CountDownLatch(1);

    boolean await(long timeout, TimeUnit unit) throws InterruptedException {
      return terminal.await(timeout, unit);
    }

    @Override
    public void onProtocolEvent(ProviderProtocolEvent event) {
      protocolEvents.add(event);
      ordered.add("protocol:" + event.eventType());
    }

    @Override
    public void onEvent(ProviderStreamEvent event) {
      normalizedEvents.add(event);
      ordered.add("event:" + event.getClass().getSimpleName());
    }

    @Override
    public void onComplete(ProviderCompletion completion) {
      this.completion.set(completion);
      ordered.add("complete");
      terminal.countDown();
    }

    @Override
    public void onError(ProviderException error) {
      this.error.set(error);
      ordered.add("error");
      terminal.countDown();
    }
  }
}
