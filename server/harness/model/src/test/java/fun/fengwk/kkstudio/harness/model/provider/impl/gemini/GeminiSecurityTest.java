package fun.fengwk.kkstudio.harness.model.provider.impl.gemini;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.cache.ProviderCacheControl;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderCompletion;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderEndpoint;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderImageBlock;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessage;
import fun.fengwk.kkstudio.harness.model.provider.ProviderMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamEvent;
import fun.fengwk.kkstudio.harness.model.provider.ProviderStreamHandler;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderStreamBridge;
import fun.fengwk.kkstudio.harness.model.provider.impl.factory.SseModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpRequestSender;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** 验证 Gemini 组件的 toString、架构无外部 SDK 依赖与凭据安全约束。 */
class GeminiSecurityTest {

  private HttpClient httpClient;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService scheduler;

  @AfterEach
  void tearDown() {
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
  void toStringNeverLeaksApiKeyOrRequestBody() {
    String sensitiveKey = "AIzaSySecretApiKey123456789";
    httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    workerExecutor = Executors.newSingleThreadExecutor();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    HttpSseTransport transport =
        new HttpSseTransport(new JdkHttpRequestSender(httpClient), scheduler);

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "p1",
            ProviderType.GOOGLE,
            "https://generativelanguage.googleapis.com",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5)));

    ModelProvider modelProvider = createProvider(transport, descriptor, sensitiveKey);
    assertFalse(modelProvider.toString().contains(sensitiveKey));
    assertFalse(modelProvider.toString().contains("AIzaSy"));

    GeminiEncodedRequest encoded =
        new GeminiEncodedRequest(
            "{\"secret\":\"super_confidential\"}".getBytes(StandardCharsets.UTF_8));
    assertFalse(encoded.toString().contains("secret"));
    assertFalse(encoded.toString().contains("super_confidential"));
  }

  /**
   * 意图：畸形 endpoint（携带 query、非 http/https 协议）在 ModelProvider 创建期即确定性失败，与其它协议同契约；失败信息固定脱敏，不回显
   * endpoint 原始内容。合法 endpoint 正常创建，Provider 只持有 descriptor。
   */
  @Test
  void rejectsMalformedEndpointAtModelProviderCreation() {
    httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    workerExecutor = Executors.newSingleThreadExecutor();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    HttpSseTransport transport =
        new HttpSseTransport(new JdkHttpRequestSender(httpClient), scheduler);

    assertNotNull(
        createProvider(
            transport, descriptor("https://generativelanguage.googleapis.com/v1beta"), "key"));

    String sensitiveEndpoint = "https://secret-host.example/v1?key=SECRET_QUERY_VALUE";
    IllegalArgumentException queryFailure =
        assertThrows(
            IllegalArgumentException.class,
            () -> createProvider(transport, descriptor(sensitiveEndpoint), "key"));
    assertEquals("endpoint must not contain query", queryFailure.getMessage());
    assertFalse(queryFailure.getMessage().contains("SECRET_QUERY_VALUE"));

    assertThrows(
        IllegalArgumentException.class,
        () -> createProvider(transport, descriptor("ftp://example.com"), "key"));
  }

  private static ProviderDescriptor descriptor(String endpoint) {
    return new ProviderDescriptor(
        "p1",
        ProviderType.GOOGLE,
        endpoint,
        new ModelCallTimeoutPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5)));
  }

  private static ModelDescriptor dummyModel() {
    return new ModelDescriptor(
        9007199254741018L,
        9007199254741008L,
        "gemini-2.5-flash",
        Set.of(ModelInputModality.TEXT),
        true,
        false,
        false,
        false);
  }

  private static final ModelVariant DEFAULT_VARIANT =
      new ModelVariant("default", null, PromptCacheRetention.NONE, null);

  /** 验证所有 JSON、SSE 以及 URI 解析失败时使用固定脱敏异常消息，绝不回显原始输入、payload 或底层异常原因。 */
  @Test
  void parsingErrors_useFixedRedactedMessages_neverLeakInputOrInternalCause() {
    String sensitiveData = "AIzaSySensitiveKeySecret12345";

    // 1. URI 解析异常脱敏
    IllegalArgumentException uriEx =
        assertThrows(
            IllegalArgumentException.class,
            () -> ProviderEndpoint.parse(":::invalid_" + sensitiveData));
    assertEquals("endpoint is not a valid URI", uriEx.getMessage());
    assertFalse(uriEx.getMessage().contains(sensitiveData));

    // 2. SSE JSON 解析异常脱敏
    ProviderStreamHandler noop =
        new ProviderStreamHandler() {
          @Override
          public void onEvent(ProviderStreamEvent event) {}

          @Override
          public void onError(ProviderException error) {}

          @Override
          public void onComplete(ProviderCompletion completion) {}
        };
    ProviderRequest req =
        new ProviderRequest(
            dummyModel(),
            DEFAULT_VARIANT,
            1024,
            "Test system instruction.",
            List.of(),
            List.of(),
            ProviderCacheControl.none());
    ProviderDescriptor desc =
        new ProviderDescriptor(
            "p1",
            ProviderType.GOOGLE,
            "https://generativelanguage.googleapis.com",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5)));
    GeminiStreamAccumulator accumulator =
        new GeminiStreamAccumulator(req, desc, new ProviderStreamBridge(noop));

    ProviderException sseEx =
        assertThrows(
            ProviderException.class,
            () -> accumulator.handleEvent("invalid_json_with_secret_" + sensitiveData));
    assertEquals(ProviderErrorKind.INVALID_RESPONSE, sseEx.kind());
    assertNull(sseEx.getCause());
    assertEquals("malformed SSE data JSON", sseEx.getMessage());
    assertFalse(sseEx.getMessage().contains(sensitiveData));

    assertMediaFailure(
        desc, "ftp://secret_" + sensitiveData, "media fileUri scheme must be http, https or gs");
    assertMediaFailure(
        desc, "https://example.invalid/%zz" + sensitiveData, "invalid media source URI");
  }

  private static void assertMediaFailure(ProviderDescriptor desc, String source, String message) {
    ProviderRequest reqInvalidMedia =
        new ProviderRequest(
            dummyModel(),
            DEFAULT_VARIANT,
            1024,
            "Test system instruction.",
            List.of(
                new ProviderMessage(
                    ProviderMessageRole.USER,
                    List.of(new ProviderImageBlock("image/png", source)))),
            List.of(),
            ProviderCacheControl.none());
    GeminiRequestEncoder encoder = new GeminiRequestEncoder();
    ProviderException mediaEx =
        assertThrows(ProviderException.class, () -> encoder.encode(reqInvalidMedia, desc));
    assertEquals(ProviderErrorKind.INVALID_REQUEST, mediaEx.kind());
    assertEquals(message, mediaEx.getMessage());
    assertNull(mediaEx.getCause());
  }

  private static ModelProvider createProvider(
      HttpSseTransport transport, ProviderDescriptor descriptor, String key) {
    return new SseModelProviderFactory(transport).create(descriptor, key);
  }
}
