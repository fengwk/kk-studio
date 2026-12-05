package fun.fengwk.kkstudio.platform.harness.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class PolicyHttpRequestSenderTest {

  @Test
  void blocksLoopbackUntilAllowlistedAndDoesNotFollowRedirects() throws Exception {
    AtomicInteger requestCount = new AtomicInteger();
    AtomicInteger redirectTargetCount = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/redirect",
        exchange -> {
          requestCount.incrementAndGet();
          exchange.getResponseHeaders().set("Location", "/target");
          exchange.sendResponseHeaders(302, -1);
          exchange.close();
        });
    server.createContext(
        "/target",
        exchange -> {
          redirectTargetCount.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/redirect");
    HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
    try {
      try (PolicyHttpRequestSender denied = sender("")) {
        IOException failure =
            assertThrows(IOException.class, () -> denied.send(request, Duration.ofSeconds(3)));
        assertEquals("Outbound destination is not allowed", failure.getMessage());
      }
      assertEquals(0, requestCount.get());

      try (PolicyHttpRequestSender allowed = sender("127.0.0.1");
          var response = allowed.send(request, Duration.ofSeconds(3))) {
        assertEquals(302, response.statusCode());
        assertEquals("/target", response.firstHeader("Location"));
      }
      assertEquals(1, requestCount.get());
      assertEquals(0, redirectTargetCount.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void streamsJdkRequestBodyThroughApache() throws Exception {
    String requestBody = "{\"model\":\"test\",\"stream\":true}";
    AtomicReference<String> receivedBody = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            receivedBody.set(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
          }
        });
    server.start();
    try (PolicyHttpRequestSender sender = sender("127.0.0.1")) {
      HttpRequest request =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(requestBody))
              .build();
      try (var response = sender.send(request, Duration.ofSeconds(3))) {
        assertEquals(204, response.statusCode());
      }
      assertEquals(requestBody, receivedBody.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void refusesUnverifiableProxyRoutes() throws Exception {
    AtomicInteger requestCount = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requestCount.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    ProxySelector proxySelector =
        proxySelector(new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", 9)));
    try (PolicyHttpRequestSender sender = sender("127.0.0.1", proxySelector)) {
      HttpRequest request =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
              .GET()
              .build();
      IOException failure =
          assertThrows(IOException.class, () -> sender.send(request, Duration.ofSeconds(3)));
      assertEquals("Outbound HTTP proxy destinations cannot be verified", failure.getMessage());
      assertEquals(0, requestCount.get());
    } finally {
      server.stop(0);
    }
  }

  private static PolicyHttpRequestSender sender(String allowedDestinations) {
    return sender(allowedDestinations, directProxySelector());
  }

  private static PolicyHttpRequestSender sender(
      String allowedDestinations, ProxySelector proxySelector) {
    return new PolicyHttpRequestSender(
        proxySelector, () -> new OutboundDestinationPolicy(allowedDestinations));
  }

  private static ProxySelector directProxySelector() {
    return proxySelector(Proxy.NO_PROXY);
  }

  private static ProxySelector proxySelector(Proxy proxy) {
    return new ProxySelector() {
      @Override
      public List<Proxy> select(URI uri) {
        return List.of(proxy);
      }

      @Override
      public void connectFailed(URI uri, SocketAddress address, IOException failure) {}
    };
  }
}
