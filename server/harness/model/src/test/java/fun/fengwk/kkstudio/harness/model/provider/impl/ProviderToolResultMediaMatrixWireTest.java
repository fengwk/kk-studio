package fun.fengwk.kkstudio.harness.model.provider.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAudioBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderContentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDocumentBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderTextBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCall;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolCallBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolResultBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.ProviderVideoBlock;
import fun.fengwk.kkstudio.harness.model.provider.impl.factory.SseModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpRequestSender;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** 校验用户内容和工具结果的媒体声明与实际 HTTP 请求。 */
class ProviderToolResultMediaMatrixWireTest {

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private static final String TOOL_CALL_ID = "call_1";
  private static final String TOOL_NAME = "get_media";
  private static final String PNG_DATA_URI = "data:image/png;base64,iVBORw0KGgo=";
  private static final String PDF_DATA_URI = "data:application/pdf;base64,JVBERi0xLjQK";

  private static final Set<ModelInputModality> ALL_MODALITIES =
      Set.of(
          ModelInputModality.TEXT,
          ModelInputModality.IMAGE,
          ModelInputModality.AUDIO,
          ModelInputModality.VIDEO,
          ModelInputModality.DOCUMENT);

  /** 被测协议及其端点解析与 wire 模型。 */
  private enum Protocol {
    OPENAI_CHAT("openai-chat", "/v1", "gpt-4o", ProviderType.OPENAI),
    OPENAI_RESPONSES("openai-responses", "/v1", "gpt-5.4-mini", ProviderType.OPENAI_RESPONSES),
    ANTHROPIC("anthropic", "/v1", "claude-3-5-sonnet", ProviderType.ANTHROPIC),
    GEMINI("gemini", "/v1beta", "gemini-2.5-flash", ProviderType.GOOGLE);

    private final String label;
    private final String basePath;
    private final String modelId;
    private final ProviderType providerType;

    Protocol(String label, String basePath, String modelId, ProviderType providerType) {
      this.label = label;
      this.basePath = basePath;
      this.modelId = modelId;
      this.providerType = providerType;
    }
  }

  private HttpServer server;
  private int port;
  private HttpClient client;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService scheduler;
  private HttpSseTransport transport;
  private final AtomicReference<byte[]> capturedBody = new AtomicReference<>();
  private CountDownLatch requestLatch;

  @BeforeEach
  void setUp() throws IOException {
    requestLatch = new CountDownLatch(1);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    port = server.getAddress().getPort();
    server.createContext(
        "/",
        exchange -> {
          byte[] body = exchange.getRequestBody().readAllBytes();
          capturedBody.set(body);
          byte[] response = "data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, response.length);
          try (var out = exchange.getResponseBody()) {
            out.write(response);
          }
          requestLatch.countDown();
        });
    server.start();

    workerExecutor = Executors.newCachedThreadPool();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    transport = new HttpSseTransport(new JdkHttpRequestSender(client), scheduler);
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

  private static Stream<Arguments> mediaCases() {
    return Stream.of(Protocol.values())
        .flatMap(
            protocol ->
                Stream.of(ModelInputModality.values())
                    .filter(m -> m != ModelInputModality.TEXT)
                    .flatMap(
                        m ->
                            Stream.of(
                                Arguments.of(protocol, m, true),
                                Arguments.of(protocol, m, false))));
  }

  @ParameterizedTest(name = "{0} {1} toolResult={2}")
  @MethodSource("mediaCases")
  void mediaMatrixHoldsAtHttpBoundary(
      Protocol protocol, ModelInputModality modality, boolean toolResult) throws Exception {
    boolean declared = protocol.providerType.mediaCapabilities().supports(modality, toolResult);
    ModelProvider provider =
        new SseModelProviderFactory(transport).create(descriptorFor(protocol), "key");
    RecordingStreamHandler handler = new RecordingStreamHandler();
    provider.stream(request(protocol, modality, toolResult), handler);

    if (!declared) {
      ProviderException error = handler.errors().get(0);
      assertNotNull(error, "unsupported modality must fail explicitly");
      assertEquals(ProviderErrorKind.INVALID_REQUEST, error.kind());
      assertNotNull(error.getMessage());
      // fail closed：绝不上游发起一个「媒体被丢弃」的请求
      assertFalse(requestLatch.await(300, TimeUnit.MILLISECONDS), "no HTTP request must be sent");
      return;
    }

    assertTrue(requestLatch.await(10, TimeUnit.SECONDS), "supported modality must reach upstream");
    JsonNode body = MAPPER.readTree(capturedBody.get());
    if (toolResult) {
      assertMediaNestedCorrectly(protocol, modality, body);
    } else {
      String payload =
          switch (modality) {
            case IMAGE -> "iVBORw0KGgo=";
            case DOCUMENT -> "JVBERi0xLjQK";
            case AUDIO -> "UklGRg==";
            case VIDEO -> "AAAAIGZ0eXA=";
            case TEXT -> throw new AssertionError();
          };
      assertTrue(body.toString().contains(payload));
    }
  }

  private ProviderDescriptor descriptorFor(Protocol protocol) {
    return new ProviderDescriptor(
        protocol.label,
        protocol.providerType,
        "http://127.0.0.1:" + port + protocol.basePath,
        new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));
  }

  /** 工具结果请求形态：USER 指令 → ASSISTANT tool call → TOOL 结果（文本 + 媒体），用于验证媒体与该次调用的绑定。 */
  private static ProviderRequest request(
      Protocol protocol, ModelInputModality modality, boolean toolResult) {
    ModelDescriptor model =
        new ModelDescriptor(
            9007199254741000L,
            9007199254740999L,
            protocol.modelId,
            ALL_MODALITIES,
            true,
            false,
            false,
            false);
    return new ProviderRequest(
        model,
        new ModelVariant("default", null, PromptCacheRetention.NONE, null),
        1024,
        "Test system instruction.",
        !toolResult
            ? List.of(new ProviderMessage(ProviderMessageRole.USER, List.of(mediaBlock(modality))))
            : List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER, List.of(new ProviderTextBlock("run the tool"))),
                new ProviderMessage(
                    ProviderMessageRole.ASSISTANT,
                    List.of(
                        new ProviderToolCallBlock(
                            new ProviderToolCall(TOOL_CALL_ID, TOOL_NAME, "{}")))),
                new ProviderMessage(
                    ProviderMessageRole.TOOL,
                    List.of(
                        new ProviderToolResultBlock(
                            TOOL_CALL_ID,
                            TOOL_NAME,
                            List.of(new ProviderTextBlock("result"), mediaBlock(modality)),
                            false,
                            "{}")))),
        List.of(),
        ProviderCacheControl.none());
  }

  private static ProviderContentBlock mediaBlock(ModelInputModality modality) {
    return switch (modality) {
      case IMAGE -> new ProviderImageBlock("image/png", PNG_DATA_URI);
      case DOCUMENT -> new ProviderDocumentBlock("application/pdf", PDF_DATA_URI);
      case AUDIO -> new ProviderAudioBlock("audio/wav", "data:audio/wav;base64,UklGRg==");
      case VIDEO -> new ProviderVideoBlock("video/mp4", "data:video/mp4;base64,AAAAIGZ0eXA=");
      case TEXT -> throw new IllegalArgumentException("TEXT is not a tool result media modality");
    };
  }

  /** 逐协议断言工具结果媒体的 wire 位置：媒体必须绑定在该次工具调用内部，而不是作为独立输入。 */
  private static void assertMediaNestedCorrectly(
      Protocol protocol, ModelInputModality modality, JsonNode body) {
    switch (protocol) {
      case OPENAI_RESPONSES -> {
        JsonNode output = findResponsesToolOutput(body);
        assertTrue(output.isArray(), "tool result media must be an output array");
        // 文本结果 + 媒体：两者按原顺序进入同一个 output 数组
        assertEquals(2, output.size());
        assertEquals("input_text", output.get(0).path("type").asString(""));
        assertEquals("result", output.get(0).path("text").asString(""));
        if (modality == ModelInputModality.IMAGE) {
          assertEquals("input_image", output.get(1).path("type").asString(""));
          assertEquals(PNG_DATA_URI, output.get(1).path("image_url").asString(""));
        } else {
          assertEquals("input_file", output.get(1).path("type").asString(""));
          assertEquals(PDF_DATA_URI, output.get(1).path("file_data").asString(""));
          assertEquals("document.pdf", output.get(1).path("filename").asString(""));
        }
      }
      case ANTHROPIC -> {
        JsonNode nested = findAnthropicToolResult(body).path("content");
        // 文本结果 + 媒体：两者按原顺序嵌套在同一个 tool_result.content 内
        assertEquals(2, nested.size());
        assertEquals("text", nested.get(0).path("type").asString(""));
        assertEquals("result", nested.get(0).path("text").asString(""));
        JsonNode block = nested.get(1);
        assertEquals("base64", block.path("source").path("type").asString(""));
        if (modality == ModelInputModality.IMAGE) {
          assertEquals("image", block.path("type").asString(""));
          assertEquals("image/png", block.path("source").path("media_type").asString(""));
          assertEquals("iVBORw0KGgo=", block.path("source").path("data").asString(""));
        } else {
          assertEquals("document", block.path("type").asString(""));
          assertEquals("application/pdf", block.path("source").path("media_type").asString(""));
          assertEquals("JVBERi0xLjQK", block.path("source").path("data").asString(""));
        }
      }
      case GEMINI -> {
        JsonNode parts = findGeminiToolResultContent(body).path("parts");
        // 媒体只作为 functionResponse 内部的 part，绝不与 functionResponse 同级
        assertEquals(1, parts.size(), "media must not be a sibling part of functionResponse");
        JsonNode functionResponse = parts.get(0).path("functionResponse");
        assertEquals(TOOL_NAME, functionResponse.path("name").asString(""));
        assertEquals(TOOL_CALL_ID, functionResponse.path("id").asString(""));
        assertEquals("result", functionResponse.path("response").path("result").asString(""));
        JsonNode nested = functionResponse.path("parts");
        assertEquals(1, nested.size());
        JsonNode inlineData = nested.get(0).path("inlineData");
        assertFalse(inlineData.has("displayName"), "v1beta schema has no displayName field");
        if (modality == ModelInputModality.IMAGE) {
          assertEquals("image/png", inlineData.path("mimeType").asString(""));
          assertEquals("iVBORw0KGgo=", inlineData.path("data").asString(""));
        } else {
          assertEquals("application/pdf", inlineData.path("mimeType").asString(""));
          assertEquals("JVBERi0xLjQK", inlineData.path("data").asString(""));
        }
      }
      case OPENAI_CHAT -> throw new IllegalStateException(
          "OpenAI Chat does not support tool result media");
    }
  }

  private static JsonNode findResponsesToolOutput(JsonNode body) {
    for (JsonNode item : body.path("input")) {
      if ("function_call_output".equals(item.path("type").asString(""))) {
        assertEquals(TOOL_CALL_ID, item.path("call_id").asString(""));
        return item.path("output");
      }
    }
    throw new AssertionError("function_call_output item not found");
  }

  private static JsonNode findAnthropicToolResult(JsonNode body) {
    for (JsonNode message : body.path("messages")) {
      for (JsonNode block : message.path("content")) {
        if ("tool_result".equals(block.path("type").asString(""))) {
          assertEquals(TOOL_CALL_ID, block.path("tool_use_id").asString(""));
          return block;
        }
      }
    }
    throw new AssertionError("tool_result block not found");
  }

  private static JsonNode findGeminiToolResultContent(JsonNode body) {
    for (JsonNode content : body.path("contents")) {
      for (JsonNode part : content.path("parts")) {
        if (part.has("functionResponse")) {
          return content;
        }
      }
    }
    throw new AssertionError("functionResponse part not found");
  }
}
