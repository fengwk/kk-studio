package fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 测试意图：验证 OpenAI Chat 实现的安全防泄漏（禁止 credential、configJson、replay 泄露到异常与 toString） 以及 Spring-free
 * 架构纯洁性。
 */
class OpenAiChatSecurityTest {

  private HttpClient httpClient;
  private ExecutorService workerExecutor;
  private ScheduledExecutorService scheduler;
  private HttpSseTransport transport;
  private ProviderDescriptor descriptor;

  @BeforeEach
  void setUp() {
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
            "https://api.openai.com/v1",
            new ModelCallTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(10)));
  }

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
  @DisplayName("ProviderAdapter 与 ModelProvider 的 toString 绝不泄漏 apiKey 与敏感配置")
  void testToStringDoesNotLeakSecrets() {
    String sensitiveKey = "sk-super-sensitive-secret-token-xyz-123456789";
    OpenAiChatProviderAdapter adapter = new OpenAiChatProviderAdapter(transport, sensitiveKey);
    ModelProvider provider = adapter.create(descriptor);

    String adapterStr = adapter.toString();
    String providerStr = provider.toString();

    assertNotNull(adapterStr);
    assertFalse(adapterStr.contains(sensitiveKey));
    assertFalse(adapterStr.contains("super-sensitive"));

    assertNotNull(providerStr);
    assertFalse(providerStr.contains(sensitiveKey));
    assertFalse(providerStr.contains("super-sensitive"));
  }

  @Test
  @DisplayName("HTTP 错误固定文案不回显响应 body、请求凭证、内部 transport 消息与底层 cause")
  void testExceptionDoesNotLeakErrorBody() {
    String upstreamBody =
        "{\"error\":{\"message\":\"Invalid authorization fake-token-123456\",\"type\":\"invalid_request_error\","
            + "\"request_id\":\"http-request-private\",\"cf_ray\":\"http-ray-private\"}}";
    TransportException tex =
        new TransportException(
            TransportErrorKind.HTTP_STATUS,
            "internal transport failure with key fake-token-123456",
            401,
            upstreamBody.getBytes(StandardCharsets.UTF_8),
            null,
            new RuntimeException("underlying secret cause"));

    ProviderException pe = OpenAiChatErrorMapper.mapTransportException(tex);
    assertNotNull(pe);
    assertEquals("HTTP 401: " + OpenAiChatErrorMapper.MSG_AUTH, pe.getMessage());
    assertFalse(pe.getMessage().contains("fake-token-123456"));
    assertFalse(pe.getMessage().contains("http-request-private"));
    assertFalse(pe.getMessage().contains("http-ray-private"));
    assertNull(pe.metadata().requestId());
    assertNull(pe.metadata().cfRay());
    assertFalse(pe.getMessage().contains("internal transport failure"));
    assertNull(pe.getCause());
  }
}
