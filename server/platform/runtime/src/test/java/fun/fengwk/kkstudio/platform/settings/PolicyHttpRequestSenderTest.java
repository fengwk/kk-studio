package fun.fengwk.kkstudio.platform.settings;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.RequestNotSentException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
  void pluginWaitsForSubscriptionOnFirstBodyRead() throws Exception {
    var subscriber = new CompletableFuture<Flow.Subscriber<? super ByteBuffer>>();
    var reader = new AtomicReference<Thread>();
    var received = new CopyOnWriteArrayList<String>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            received.add(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
          }
        });
    server.start();
    try (var sender = sender("127.0.0.1");
        var executor = Executors.newSingleThreadExecutor()) {
      var timeout = Duration.ofSeconds(3);
      var request =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
              .timeout(timeout)
              .POST(HttpRequest.BodyPublishers.fromPublisher(subscriber::complete))
              .build();
      var sent =
          executor.submit(
              () -> {
                reader.set(Thread.currentThread());
                var response = sender.pluginClient().send(request, timeout);
                try (var body = response.body()) {
                  return response.statusCode();
                }
              });
      try {
        var target = subscriber.get(1, TimeUnit.SECONDS);
        await()
            .atMost(Duration.ofSeconds(2))
            .until(
                () ->
                    sent.isDone()
                        || Arrays.stream(reader.get().getStackTrace())
                            .anyMatch(
                                frame ->
                                    frame.getClassName().equals(target.getClass().getName())
                                        && frame.getMethodName().equals("read")));
        HttpRequest.BodyPublishers.ofString("first chunk").subscribe(target);
        assertEquals(204, sent.get(3, TimeUnit.SECONDS));
        assertEquals(List.of("first chunk"), received);
      } finally {
        sent.cancel(true);
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void pluginCancelsSubscriptionArrivingAfterBodyTimeout() throws Exception {
    var subscriber = new CompletableFuture<Flow.Subscriber<? super ByteBuffer>>();
    try (var silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        var sender = sender("127.0.0.1");
        var executor = Executors.newSingleThreadExecutor()) {
      var timeout = Duration.ofMillis(500);
      var request =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/"))
              .timeout(timeout)
              .POST(HttpRequest.BodyPublishers.fromPublisher(subscriber::complete))
              .build();
      var sent =
          executor.submit(
              () ->
                  assertThrows(
                      IOException.class, () -> sender.pluginClient().send(request, timeout)));
      try {
        var failure = sent.get(2, TimeUnit.SECONDS);
        var late = mock(Flow.Subscription.class);
        subscriber.get(1, TimeUnit.SECONDS).onSubscribe(late);
        assertAll(
            () -> assertEquals(HttpTimeoutException.class, failure.getClass()),
            () -> verify(late).cancel(),
            () -> verifyNoMoreInteractions(late));
      } finally {
        sent.cancel(true);
      }
    }
  }

  @Test
  @ResourceLock("jvm-proxy-selector")
  void explainsProxyRejectionToProviderAndPluginAndAcceptsBypass() throws Exception {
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
    String proxy = "http://127.0.0.1:9";
    String host = "127.0.0.1";
    Duration timeout = Duration.ofSeconds(3);
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create("http://" + host + ":" + server.getAddress().getPort() + "/"))
            .timeout(timeout)
            .GET()
            .build();
    var snapshot = SystemSettingsTestFixture.snapshot(settings(proxy, "", host));
    // Both production beans must reject proxy routing and pick up a live bypass without rebuilding.
    try {
      new ApplicationContextRunner()
          .withUserConfiguration(SystemNetworkConfiguration.class, OutboundHttpConfiguration.class)
          .withBean(SystemSettingsSnapshot.class, () -> snapshot)
          .run(
              context -> {
                var provider = context.getBean(HttpRequestSender.class);
                var plugin = context.getBean(PluginHttpClient.class);
                var providerFailure =
                    assertThrowsExactly(
                        OutboundProxyConflictException.class,
                        () -> provider.send(request, timeout));
                var pluginFailure =
                    assertThrowsExactly(
                        DestinationException.class, () -> plugin.send(request, timeout));
                var pluginValidationFailure =
                    assertThrowsExactly(
                        DestinationException.class, () -> plugin.validate(request.uri()));
                String expected =
                    "The system HTTP proxy is selected, but this request requires a direct connection to a pinned destination. Add the destination host to backendNetwork.noProxyHosts and retry.";
                assertAll(
                    () -> assertEquals(expected, providerFailure.getMessage()),
                    () -> assertEquals(expected, pluginFailure.getMessage()),
                    () -> assertEquals(expected, pluginValidationFailure.getMessage()),
                    () -> assertEquals(0, requestCount.get()));
                SystemSettingsTestFixture.replace(snapshot, settings(proxy, host, host));
                try (var response = provider.send(request, timeout)) {
                  assertEquals(200, response.statusCode());
                }
                try (var body = plugin.send(request, timeout).body()) {
                  assertEquals(-1, body.read());
                }
                assertEquals(2, requestCount.get());
              });
    } finally {
      server.stop(0);
    }
  }

  /** Long streams must not queue behind each other; callers own the concurrency limit. */
  @Test
  void concurrentRequestsToOneDestinationAllReachTheServer() throws Exception {
    int concurrency = 32;
    CountDownLatch arrived = new CountDownLatch(concurrency);
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (ExecutorService serverThreads = Executors.newVirtualThreadPerTaskExecutor();
        ExecutorService clientThreads = Executors.newVirtualThreadPerTaskExecutor();
        PolicyHttpRequestSender sender = sender("127.0.0.1")) {
      server.setExecutor(serverThreads);
      server.createContext(
          "/",
          exchange -> {
            try (exchange) {
              arrived.countDown();
              release.await();
              exchange.sendResponseHeaders(204, -1);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      server.start();
      HttpRequest request =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
              .build();
      List<Future<Integer>> responses = new ArrayList<>();
      for (int index = 0; index < concurrency; index++) {
        responses.add(
            clientThreads.submit(
                () -> {
                  try (var response = sender.send(request, Duration.ofSeconds(20))) {
                    return response.statusCode();
                  }
                }));
      }
      boolean allArrived = arrived.await(5, TimeUnit.SECONDS);
      long waiting = arrived.getCount();
      release.countDown();
      assertTrue(allArrived, waiting + " requests never reached the server");
      for (Future<Integer> response : responses) {
        assertEquals(204, response.get(10, TimeUnit.SECONDS));
      }
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  /** Only failures before the connection is ready prove that the destination received nothing. */
  @Test
  void tellsPluginsWhetherAFailedRequestMayHaveArrived() throws Exception {
    InetAddress loopback = InetAddress.getByName("127.0.0.1");
    // Reserve a TCP port without listening; the separate silent listener accepts TCP handshakes.
    try (Socket refusing = new Socket(Proxy.NO_PROXY);
        ServerSocket silent = new ServerSocket(0, 16, loopback);
        PolicyHttpRequestSender sender = sender("127.0.0.1")) {
      refusing.bind(new InetSocketAddress(loopback, 0));
      PluginHttpClient client = sender.pluginClient();
      assertEquals(
          "Outbound HTTP connection failed",
          assertThrowsExactly(
                  RequestNotSentException.class,
                  () -> send(client, "http://127.0.0.1:" + refusing.getLocalPort() + "/"))
              .getMessage());
      assertEquals(
          "Outbound HTTP connection timed out",
          assertThrowsExactly(
                  RequestNotSentException.class,
                  () -> send(client, "https://127.0.0.1:" + silent.getLocalPort() + "/"))
              .getMessage());
      assertEquals(
          "Outbound destination is invalid",
          assertThrowsExactly(
                  DestinationException.class, () -> send(client, "http://127.0.0.1:1/#part"))
              .getMessage());
      assertEquals(
          "Outbound HTTP request timed out",
          assertThrowsExactly(
                  HttpTimeoutException.class,
                  () -> send(client, "http://127.0.0.1:" + silent.getLocalPort() + "/"))
              .getMessage());
    }
    AtomicInteger received = new AtomicInteger();
    HttpServer dropping = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
    dropping.createContext(
        "/",
        exchange -> {
          received.incrementAndGet();
          exchange.close();
        });
    dropping.start();
    try (PolicyHttpRequestSender sender = sender("127.0.0.1")) {
      String target = "http://127.0.0.1:" + dropping.getAddress().getPort() + "/";
      assertEquals(
          "Outbound HTTP request failed",
          assertThrowsExactly(IOException.class, () -> send(sender.pluginClient(), target))
              .getMessage());
      assertEquals(1, received.get());
    } finally {
      dropping.stop(0);
    }
  }

  private static PluginHttpClient.Response send(PluginHttpClient client, String target)
      throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(target)).timeout(Duration.ofMillis(500)).build();
    return client.send(request, Duration.ofMillis(300));
  }

  /** The three plugin API clients share this route; preflight never authorizes the next request. */
  @Test
  void pluginRequestsPinFreshCheckedAddressesAndNeverSendCredentialsToRedirectTargets()
      throws Exception {
    AtomicInteger lookups = new AtomicInteger();
    AtomicInteger hits = new AtomicInteger();
    AtomicInteger redirected = new AtomicInteger();
    AtomicReference<String> hostHeader = new AtomicReference<>();
    AtomicReference<String> authorization = new AtomicReference<>();
    AtomicReference<String> redirectHost = new AtomicReference<>("untrusted.test");
    InetAddress loopback = InetAddress.getByName("127.0.0.1");
    InetAddress publicAddress = InetAddress.getByName("93.184.215.14");
    HttpServer server = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
    int port = server.getAddress().getPort();
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            hits.incrementAndGet();
            hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange
                .getResponseHeaders()
                .set("Location", "http://" + redirectHost.get() + ":" + port + "/target");
            exchange.sendResponseHeaders(302, -1);
          }
        });
    server.createContext(
        "/target",
        exchange -> {
          try (exchange) {
            redirected.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
          }
        });
    server.start();
    var allowlist = new AtomicReference<>("trusted.test,allowed-redirect.test");
    var resolver =
        new OutboundDestinationResolver(
            () -> new OutboundDestinationPolicy(allowlist.get()),
            host -> {
              if (host.equals("trusted.test") && lookups.getAndIncrement() == 0) {
                return new InetAddress[] {publicAddress};
              }
              return new InetAddress[] {loopback};
            });
    Duration budget = Duration.ofSeconds(3);
    URI origin = URI.create("http://trusted.test:" + port);
    HttpRequest request =
        HttpRequest.newBuilder(origin)
            .timeout(budget)
            .header("Authorization", "Bearer test-fixture")
            .build();
    try (var sender = new PolicyHttpRequestSender(directProxySelector(), resolver)) {
      var client = sender.pluginClient();
      client.validate(origin);
      allowlist.set("");
      var blocked = assertThrows(DestinationException.class, () -> client.send(request, budget));
      assertEquals("Outbound destination is not allowed", blocked.getMessage());
      assertEquals(0, hits.get());

      allowlist.set("trusted.test,allowed-redirect.test");
      try (var redirect = client.send(request, budget).body()) {
        assertEquals(-1, redirect.read());
      }
      assertEquals(
          3, lookups.get()); // Validation and two sends, never a second lookup during connect.
      assertEquals(1, hits.get());
      assertEquals("trusted.test:" + port, hostHeader.get());
      assertEquals("Bearer test-fixture", authorization.get());
      assertEquals(0, redirected.get());

      redirectHost.set("allowed-redirect.test");
      var response = client.send(request, budget);
      try (var body = response.body()) {
        assertEquals(302, response.statusCode());
        assertEquals(-1, body.read());
      }
      assertEquals(2, hits.get());
      assertEquals(0, redirected.get());
    } finally {
      server.stop(0);
    }
  }

  private static SystemSettings settings(String proxy, String bypass, String allowlist) {
    var defaults = SystemSettingsTestFixture.DEFAULT;
    return new SystemSettings(
        defaults.tool(),
        defaults.aiRuntime(),
        defaults.environment(),
        new SystemSettings.BackendNetwork(proxy, bypass, allowlist),
        defaults.storageMedia(),
        defaults.mux(),
        defaults.advanced());
  }

  private static PolicyHttpRequestSender sender(String allowedDestinations) {
    return sender(allowedDestinations, directProxySelector());
  }

  private static PolicyHttpRequestSender sender(
      String allowedDestinations, ProxySelector proxySelector) {
    return new PolicyHttpRequestSender(
        proxySelector,
        new OutboundDestinationResolver(
            () -> new OutboundDestinationPolicy(allowedDestinations), InetAddress::getAllByName));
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
