package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.gemini.GeminiModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat.OpenAiChatModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.HarnessPostgresSpringTestSupport;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

class ModelExecutionConfigurationTest extends HarnessPostgresSpringTestSupport {

  @Autowired private ModelProviderFactory factory;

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

  @Test
  void composesPlatformModelGatewayWithSharedExecutorAndConfig() {
    assertNotNull(platformModelGateway);
  }

  /** 意图：生产模型请求使用地址固定、禁重定向的 shared sender，并由独立 Watchdog 驱动 SSE 超时。 */
  @Test
  void configuresManagedNativeProviderTransport() {
    assertNotNull(modelExecutionRequestSender);
    assertNotNull(factory);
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
    SystemSettingsTestFixture.replace(
        systemSettingsSnapshot, withAllowedDestination(originalSettings, "127.0.0.1"));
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
      SystemSettingsTestFixture.replace(systemSettingsSnapshot, originalSettings);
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
  void createsNativeModelProviderForEachType() {
    assertInstanceOf(OpenAiChatModelProvider.class, create(ProviderType.OPENAI));
    assertInstanceOf(OpenAiResponsesModelProvider.class, create(ProviderType.OPENAI_RESPONSES));
    assertInstanceOf(AnthropicModelProvider.class, create(ProviderType.ANTHROPIC));
    assertInstanceOf(GeminiModelProvider.class, create(ProviderType.GOOGLE));
  }

  private ModelProvider create(ProviderType type) {
    return factory.create(
        new ProviderDescriptor(
            "provider-" + type.wireValue(),
            type,
            "https://provider.example/v1",
            ModelCallTimeoutPolicy.DEFAULT),
        "credential");
  }
}
