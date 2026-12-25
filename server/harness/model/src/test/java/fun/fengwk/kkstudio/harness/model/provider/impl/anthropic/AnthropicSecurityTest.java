package fun.fengwk.kkstudio.harness.model.provider.impl.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.ModelFailureMetadata;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpRequestSender;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.TransportException;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/** 验证 Anthropic 组件的 toString 与异常脱敏安全约束。 */
class AnthropicSecurityTest {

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
    String sensitiveKey = "sk-ant-api03-TOP-SECRET-KEY-123456789";
    httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    workerExecutor = Executors.newSingleThreadExecutor();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    HttpSseTransport transport =
        new HttpSseTransport(new JdkHttpRequestSender(httpClient), scheduler);

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, sensitiveKey);
    assertFalse(adapter.toString().contains(sensitiveKey));
    assertFalse(adapter.toString().contains("sk-ant"));

    ProviderDescriptor descriptor =
        new ProviderDescriptor(
            "p1",
            ProviderType.ANTHROPIC,
            "https://api.anthropic.com/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5)));

    AnthropicModelProvider modelProvider = (AnthropicModelProvider) adapter.create(descriptor);
    assertFalse(modelProvider.toString().contains(sensitiveKey));
    assertFalse(modelProvider.toString().contains("sk-ant"));

    AnthropicEncodedRequest encoded =
        new AnthropicEncodedRequest(
            "{\"secret\":\"payload_content\"}".getBytes(StandardCharsets.UTF_8),
            List.of("interleaved-thinking-2025-05-14"));
    assertFalse(encoded.toString().contains("secret"));
    assertFalse(encoded.toString().contains("payload_content"));
    assertTrue(encoded.toString().contains("betaFeatureCount=1"));
  }

  @Test
  void rejectsNonAnthropicDescriptor() {
    httpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    workerExecutor = Executors.newSingleThreadExecutor();
    scheduler = Executors.newSingleThreadScheduledExecutor();
    HttpSseTransport transport =
        new HttpSseTransport(new JdkHttpRequestSender(httpClient), scheduler);

    AnthropicProviderAdapter adapter = new AnthropicProviderAdapter(transport, "key");
    ProviderDescriptor openAiDescriptor =
        new ProviderDescriptor(
            "p2",
            ProviderType.OPENAI,
            "https://api.openai.com/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(10), Duration.ofSeconds(5)));

    assertThrows(IllegalArgumentException.class, () -> adapter.create(openAiDescriptor));
  }

  @Test
  void errorMappingNeverLeaksSensitiveUrlOrCause() {
    String secret = "fake-secret-bearer";
    TransportException ex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "http://api.anthropic.com/v1/messages failed with key " + secret,
            401,
            ("{\"error\":{\"type\":\"authentication_error\",\"code\":\"fake-code\",\"request_id\":\"fake-request-id\",\"cf_ray\":\"fake-cf-ray\",\"message\":\"invalid key "
                    + secret
                    + "\"}}")
                .getBytes(StandardCharsets.UTF_8),
            Map.of(
                "x-request-id", List.of("fake-header-request-id"),
                "cf-ray", List.of("fake-header-cf-ray")),
            new RuntimeException("cause containing " + secret));

    ProviderException mapped = AnthropicErrorMapper.mapTransportException(ex);
    assertNull(mapped.getCause());
    assertEquals("HTTP 401: " + AnthropicErrorMapper.MSG_AUTH, mapped.getMessage());
    assertFalse(mapped.getMessage().contains(secret));
    assertFalse(mapped.getMessage().contains("fake-code"));
    assertFalse(mapped.getMessage().contains("fake-request-id"));
    assertFalse(mapped.getMessage().contains("fake-cf-ray"));
    assertFalse(mapped.getMessage().contains("fake-header-request-id"));
    assertFalse(mapped.getMessage().contains("fake-header-cf-ray"));
    assertNull(mapped.metadata().requestId());
    assertNull(mapped.metadata().cfRay());
    assertEquals(
        ModelFailureMetadata.TransportStage.BEFORE_HEADERS, mapped.metadata().transportStage());
    assertFalse(mapped.getMessage().contains("api.anthropic.com"));
    assertFalse(mapped.getMessage().contains("failed with key"));
  }
}
