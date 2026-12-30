package fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.RecordingStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.impl.factory.SseModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpRequestSender;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 测试意图：验证 OpenAI Chat Completions 在复杂网络传输层分片（包括极端 1 字节网络刷新、多字节 UTF-8 跨 chunk、随机 chunk 切分） 以及端到端本地
 * HTTP SSE 服务下的健壮流式解码与事件聚合。
 */
class OpenAiChatStreamingDecoderTest {

  private HttpServer server;
  private int port;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService scheduler;
  private HttpClient httpClient;
  private HttpSseTransport transport;
  private ProviderDescriptor descriptor;
  private ModelDescriptor modelDesc;
  private ModelVariant defaultVariant;

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    port = server.getAddress().getPort();
    server.start();

    workerExecutor = Executors.newCachedThreadPool();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    httpClient =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    transport = new HttpSseTransport(new JdkHttpRequestSender(httpClient), scheduler);

    descriptor =
        new ProviderDescriptor(
            "openai",
            ProviderType.OPENAI,
            "http://127.0.0.1:" + port,
            new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));
    modelDesc =
        new ModelDescriptor(
            9007199254740997L,
            9007199254741011L,
            "gpt-4o",
            Set.of(ModelInputModality.TEXT),
            true,
            false,
            false,
            false);
    defaultVariant = new ModelVariant("default", null, PromptCacheRetention.NONE, null);
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.stop(0);
    }
    if (httpClient != null) {
      httpClient.shutdownNow();
    }
    if (workerExecutor != null) {
      workerExecutor.shutdownNow();
    }
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  @Test
  @DisplayName("网络传输层 1 字节步长强制 flush 及多字节 UTF-8（中文、emoji）解码一致性")
  void testSingleByteChunksWithMultibyteUtf8() throws Exception {
    String sseData =
        """
        data: {"id":"c-utf8","choices":[{"index":0,"delta":{"content":"你好，世界！🌍"},"finish_reason":null}]}

        data: {"id":"c-utf8","choices":[{"index":0,"delta":{"content":"测试通过。"},"finish_reason":"stop"}]}

        data: {"id":"c-utf8","usage":{"prompt_tokens":10,"completion_tokens":5}}

        data: [DONE]

        """;

    server.createContext(
        "/chat/completions",
        exchange -> {
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream os = exchange.getResponseBody()) {
            byte[] bytes = sseData.getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
              os.write(b);
              os.flush();
            }
          }
        });

    ModelProvider provider = createProvider(transport, descriptor, "test-key");

    ProviderRequest request =
        new ProviderRequest(
            modelDesc,
            defaultVariant,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());
    RecordingStreamHandler recordingHandler = new RecordingStreamHandler();
    provider.stream(request, recordingHandler);

    assertFalse(recordingHandler.completions().isEmpty());
    assertEquals("你好，世界！🌍测试通过。", recordingHandler.completions().get(0).response().text());
    assertEquals(
        GenerationStopReason.COMPLETE,
        recordingHandler.completions().get(0).response().stopReason());
  }

  @Test
  @DisplayName("随机分片步长模拟复杂网络抖动")
  void testRandomChunkSlices() throws Exception {
    String sseData =
        """
        data: {"id":"c-rnd","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"思考中..."},"finish_reason":null}]}

        data: {"id":"c-rnd","choices":[{"index":0,"delta":{"content":"最终答复。"},"finish_reason":"stop"}]}

        data: {"id":"c-rnd","usage":{"prompt_tokens":10,"completion_tokens":5}}

        data: [DONE]

        """;

    server.createContext(
        "/chat/completions",
        exchange -> {
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream os = exchange.getResponseBody()) {
            byte[] bytes = sseData.getBytes(StandardCharsets.UTF_8);
            Random rnd = new Random(42);
            int offset = 0;
            while (offset < bytes.length) {
              int sliceLen = Math.min(rnd.nextInt(7) + 1, bytes.length - offset);
              os.write(bytes, offset, sliceLen);
              os.flush();
              offset += sliceLen;
            }
          }
        });

    ModelProvider provider = createProvider(transport, descriptor, "test-key");

    ProviderRequest request =
        new ProviderRequest(
            modelDesc,
            defaultVariant,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());
    RecordingStreamHandler recordingHandler = new RecordingStreamHandler();
    provider.stream(request, recordingHandler);

    assertFalse(recordingHandler.completions().isEmpty());
    assertEquals("最终答复。", recordingHandler.completions().get(0).response().text());
    assertEquals("思考中...", recordingHandler.completions().get(0).response().thinking());
    assertEquals(
        GenerationStopReason.COMPLETE,
        recordingHandler.completions().get(0).response().stopReason());
  }

  @Test
  @DisplayName("端到端 SSE 空白可选元数据不覆盖已观测值")
  void testEndToEndHttpStreamingRetainsNonBlankMetadata() throws Exception {
    server.createContext(
        "/chat/completions",
        exchange -> {
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (OutputStream os = exchange.getResponseBody()) {
            os.write(
                "data: {\"id\":\"http-1\",\"service_tier\":\"default\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"},\"finish_reason\":null}]}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "data: {\"id\":\"http-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" from HTTP!\"},\"finish_reason\":\"stop\"}]}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write(
                "data: {\"id\":\"\",\"service_tier\":\" \",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\n"
                    .getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            os.flush();
          }
        });

    ModelProvider provider = createProvider(transport, descriptor, "test-api-key");

    ProviderRequest request =
        new ProviderRequest(
            modelDesc,
            defaultVariant,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("Hi")))),
            List.of(),
            ProviderCacheControl.none());
    RecordingStreamHandler recordingHandler = new RecordingStreamHandler();
    provider.stream(request, recordingHandler);

    assertEquals(List.of(), recordingHandler.errors());
    assertEquals(1, recordingHandler.completions().size());
    var response = recordingHandler.completions().getFirst().response();
    assertEquals("Hello from HTTP!", response.text());
    assertEquals(GenerationStopReason.COMPLETE, response.stopReason());
    assertEquals("http-1", response.requestId());
    assertEquals("default", response.serviceTier());
    assertEquals(2, recordingHandler.events().size());
  }

  private static ModelProvider createProvider(
      HttpSseTransport transport, ProviderDescriptor descriptor, String key) {
    return new SseModelProviderFactory(transport).create(descriptor, key);
  }
}
