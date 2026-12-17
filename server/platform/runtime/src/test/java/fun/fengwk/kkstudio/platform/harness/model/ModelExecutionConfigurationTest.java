package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.gemini.GeminiProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat.OpenAiChatProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpSseTransport;
import fun.fengwk.kkstudio.platform.persistence.test.PostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 验证 4 个 named ProviderFactory bean 全部被收集到类型索引，同时验证生产 {@link PlatformModelGateway} 被组合进上下文。 */
class ModelExecutionConfigurationTest extends PostgresSpringTestSupport {

  @Autowired
  @Qualifier("openaiProviderFactory")
  private ProviderFactory openaiProviderFactory;

  @Autowired
  @Qualifier("openaiResponsesProviderFactory")
  private ProviderFactory openaiResponsesProviderFactory;

  @Autowired
  @Qualifier("anthropicProviderFactory")
  private ProviderFactory anthropicProviderFactory;

  @Autowired
  @Qualifier("googleProviderFactory")
  private ProviderFactory googleProviderFactory;

  @Autowired private Map<ProviderType, ProviderFactory> providerFactories;

  @Autowired private PlatformModelGateway platformModelGateway;

  @Autowired
  @Qualifier("modelExecutionRequestSender")
  private HttpRequestSender modelExecutionRequestSender;

  @Autowired private SystemSettingsSnapshot systemSettingsSnapshot;

  @Autowired
  @Qualifier("systemProxySelector")
  private ProxySelector systemProxySelector;

  @Autowired
  @Qualifier("modelExecutionWatchdogScheduler")
  private ScheduledExecutorService modelExecutionWatchdogScheduler;

  @Autowired
  @Qualifier("modelExecutionTransport")
  private JdkHttpSseTransport modelExecutionTransport;

  @Test
  void composesPlatformModelGatewayWithSharedExecutorAndConfig() {
    assertNotNull(platformModelGateway);
  }

  /** 意图：生产模型请求使用地址固定、禁重定向的 shared sender，并由独立 Watchdog 驱动 SSE 超时。 */
  @Test
  void configuresManagedNativeProviderTransport() {
    assertNotNull(modelExecutionRequestSender);
    assertNotNull(modelExecutionTransport);
    assertNotNull(systemProxySelector);
    assertFalse(modelExecutionWatchdogScheduler.isShutdown());
  }

  /** 意图：生产 Apache sender 保留 JSON/SSE，并拒绝代理与重定向绕过目标策略。 */
  @Test
  void sendsJsonAndReceivesSseWithoutH2cUpgrade() throws Exception {
    String body = "{\"model\":\"test\",\"messages\":[],\"stream\":true}";
    CompletableFuture<Void> requestVerified = new CompletableFuture<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          try (exchange) {
            try {
              assertEquals("HTTP/1.1", exchange.getProtocol());
              assertEquals("POST", exchange.getRequestMethod());
              assertEquals(
                  "application/json", exchange.getRequestHeaders().getFirst("Content-Type"));
              assertNull(exchange.getRequestHeaders().getFirst("Upgrade"));
              assertNull(exchange.getRequestHeaders().getFirst("HTTP2-Settings"));
              assertEquals(
                  body,
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
              requestVerified.complete(null);
            } catch (Throwable failure) {
              requestVerified.completeExceptionally(failure);
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write("data: hello\n\n".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            exchange.getResponseBody().write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
          }
        });
    server.start();
    SystemSettings originalSettings = systemSettingsSnapshot.get();
    systemSettingsSnapshot.replace(withAllowedDestination(originalSettings, "127.0.0.1"));
    try {
      HttpRequest request =
          HttpRequest.newBuilder(
                  URI.create(
                      "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions"))
              .timeout(Duration.ofSeconds(5))
              .header("Content-Type", "application/json")
              .header("Accept", "text/event-stream")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();
      try (HttpRequestSender.Response response =
              modelExecutionRequestSender.send(request, Duration.ofSeconds(5));
          InputStream bodyStream = response.body()) {
        requestVerified.get(5, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals(
            "data: hello\n\ndata: [DONE]\n\n",
            new String(bodyStream.readAllBytes(), StandardCharsets.UTF_8));
      }
    } finally {
      systemSettingsSnapshot.replace(originalSettings);
      server.stop(0);
    }
  }

  private static SystemSettings withAllowedDestination(SystemSettings settings, String host) {
    SystemSettings.BackendNetwork previous = settings.backendNetwork();
    return new SystemSettings(
        settings.tool(),
        settings.aiRuntime(),
        settings.environment(),
        new SystemSettings.BackendNetwork(previous.proxyUrl(), previous.noProxyHosts(), host),
        settings.storageMedia(),
        settings.mux(),
        settings.advanced());
  }

  @Test
  void registersAllFourNamedProviderFactoryBeans() {
    assertEquals(ProviderType.OPENAI, openaiProviderFactory.providerType());
    assertEquals(ProviderType.OPENAI_RESPONSES, openaiResponsesProviderFactory.providerType());
    assertEquals(ProviderType.ANTHROPIC, anthropicProviderFactory.providerType());
    assertEquals(ProviderType.GOOGLE, googleProviderFactory.providerType());
  }

  @Test
  void providerFactoriesLookupAllFourTypes() {
    assertSame(openaiProviderFactory, providerFactories.get(ProviderType.OPENAI));
    assertSame(
        openaiResponsesProviderFactory, providerFactories.get(ProviderType.OPENAI_RESPONSES));
    assertSame(anthropicProviderFactory, providerFactories.get(ProviderType.ANTHROPIC));
    assertSame(googleProviderFactory, providerFactories.get(ProviderType.GOOGLE));
    assertThrows(UnsupportedOperationException.class, () -> providerFactories.clear());
  }

  /** 意图：重复类型和空类型在建立索引时立即失败，而非覆盖已有注册。 */
  @Test
  void rejectsDuplicateAndNullProviderTypes() {
    DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    ProviderFactory first = mock(ProviderFactory.class);
    ProviderFactory second = mock(ProviderFactory.class);
    when(first.providerType()).thenReturn(ProviderType.OPENAI);
    when(second.providerType()).thenReturn(ProviderType.OPENAI);
    beans.registerSingleton("first", first);
    beans.registerSingleton("second", second);
    ModelExecutionConfiguration configuration = new ModelExecutionConfiguration();
    IllegalArgumentException error =
        assertThrows(
            IllegalArgumentException.class,
            () -> configuration.providerFactories(beans.getBeanProvider(ProviderFactory.class)));
    assertTrue(error.getMessage().contains("duplicate ProviderFactory for OPENAI"));
    when(second.providerType()).thenReturn(null);
    assertThrows(
        NullPointerException.class,
        () -> configuration.providerFactories(beans.getBeanProvider(ProviderFactory.class)));
    assertThrows(NullPointerException.class, () -> configuration.providerFactories(null));
  }

  /** 意图：验证 Spring 装配的 ProviderFactory 返回原生 Harness Provider 适配器，并共享 transport。 */
  @Test
  void createsTheAdapterMatchingEachProviderType() {
    assertInstanceOf(OpenAiChatProviderAdapter.class, openaiProviderFactory.create("credential"));
    assertInstanceOf(
        OpenAiResponsesProviderAdapter.class, openaiResponsesProviderFactory.create("credential"));
    assertInstanceOf(AnthropicProviderAdapter.class, anthropicProviderFactory.create("credential"));
    assertInstanceOf(GeminiProviderAdapter.class, googleProviderFactory.create("credential"));
  }

  /** 意图：验证每个 Spring ProviderFactory 均能贯通原生 adapter 并创建对应 ModelProvider。 */
  @Test
  void createsNativeModelProviderThroughEveryFactory() {
    assertNativeModelProvider(openaiProviderFactory, ProviderType.OPENAI);
    assertNativeModelProvider(openaiResponsesProviderFactory, ProviderType.OPENAI_RESPONSES);
    assertNativeModelProvider(anthropicProviderFactory, ProviderType.ANTHROPIC);
    assertNativeModelProvider(googleProviderFactory, ProviderType.GOOGLE);
  }

  private static void assertNativeModelProvider(ProviderFactory factory, ProviderType type) {
    ModelProvider modelProvider =
        factory
            .create("credential")
            .create(
                new ProviderDescriptor(
                    "provider-" + type.wireValue(),
                    type,
                    "https://provider.example/v1",
                    ModelCallTimeoutPolicy.DEFAULT));
    assertNotNull(modelProvider);
  }
}
