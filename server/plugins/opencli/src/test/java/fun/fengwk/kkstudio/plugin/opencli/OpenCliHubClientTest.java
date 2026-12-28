package fun.fengwk.kkstudio.plugin.opencli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/** 用本机 HTTP 服务验证 JDK 测试客户端。 */
@ResourceLock("jvm-proxy-selector")
class OpenCliHubClientTest {

  private static final String API_KEY = "test-api-key";

  private HttpServer server;
  private OpenCliSettings settings;
  private PluginCredentialAccess credentials;
  private OpenCliHubClient client;

  /** 测试适配器使用本机代理，不解析远端 Hub 域名。 */
  @Test
  void usesTheInstalledSystemProxy() {
    ProxySelector previous = ProxySelector.getDefault();
    ProxySelector selector = mock(ProxySelector.class);
    when(selector.select(any(URI.class)))
        .thenReturn(
            List.of(
                new Proxy(
                    Proxy.Type.HTTP,
                    new InetSocketAddress("127.0.0.1", server.getAddress().getPort()))));
    server.createContext(
        "/api/resources/dates",
        exchange -> {
          assertEquals("Bearer " + API_KEY, exchange.getRequestHeaders().getFirst("Authorization"));
          exchange.getRequestBody().readAllBytes();
          respond(exchange, 200, "{\"success\":true,\"data\":[]}");
        });
    try {
      ProxySelector.setDefault(selector);
      OpenCliHubClient proxied =
          OpenCliHubClientTestFixture.client(
              openCliSettings("http://unresolvable.invalid"), credentials);
      proxied.probeConnection();
      proxied.close();
    } finally {
      ProxySelector.setDefault(previous);
    }
  }

  @BeforeEach
  void setUp() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    settings = openCliSettings("http://127.0.0.1:" + server.getAddress().getPort());
    credentials = fakeCredentialAccess(API_KEY);
    client = OpenCliHubClientTestFixture.client(settings, credentials);
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
    server.stop(0);
  }

  @Test
  void rejectsRedirectAndAcceptsIpv6Origin() {
    server.createContext(
        "/api/resources/dates",
        exchange -> {
          exchange.getResponseHeaders().set("Location", "/api/resources/target");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });

    OpenCliHubException redirect = assertThrows(OpenCliHubException.class, client::probeConnection);
    // 重定向只有 HTTP 状态进入公开错误，Location header 不回显，也不被跟随。
    assertEquals("OpenCLI Hub HTTP 302", redirect.getMessage());
    assertFalse(redirect.getMessage().contains("/api/resources/target"));
    assertNull(redirect.getCause());

    // IPv6 baseUrl 正常支持
    OpenCliHubClient ipv6Client =
        OpenCliHubClientTestFixture.client(openCliSettings("http://[::1]:8080"), credentials);
    ipv6Client.close();
  }

  private static OpenCliSettings openCliSettings(String baseUrl) {
    return new OpenCliSettings(true, baseUrl, 5_000, 120_000);
  }

  private static PluginCredentialAccess fakeCredentialAccess(String apiKey) {
    String payload = "{\"apiKey\":\"" + apiKey + "\"}";
    PluginCredentialSnapshot snapshot =
        new PluginCredentialSnapshot(
            UUID.randomUUID(), "opencli", PluginCredentialKind.STATIC_KEY, null, null, 0L, payload);
    return new PluginCredentialAccess() {
      @Override
      public PluginCredentialSnapshot resolve() {
        return snapshot;
      }

      @Override
      public boolean rejectUsed(PluginCredentialSnapshot target, String error) {
        return true;
      }
    };
  }

  private static void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }
}
