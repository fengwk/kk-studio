package fun.fengwk.kkstudio.plugin.opencli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 使用真实本机 HTTP 响应验证 headers 与 body 的超时边界，而非模拟 InputStream。 */
@Timeout(10)
class OpenCliResponseDeadlineTest {

  @Test
  void stalledJsonAndErrorBodiesFailAndCloseRealConnection() throws Exception {
    // 不完整 2xx JSON 和非 2xx 错误都必须受整体预算约束，并通知服务端连接关闭。
    for (int status : new int[] {200, 500}) {
      try (Endpoint endpoint = new Endpoint(status, "100", "application/json", "{", true)) {
        OpenCliHubException failure =
            assertThrows(OpenCliHubException.class, () -> endpoint.client().probeConnection());
        assertTrue(hasTimeout(failure));
        assertFalse(failure.getMessage().contains(endpoint.origin()));
        assertEquals(-1, endpoint.peerRead.get(1, TimeUnit.SECONDS));
      }
    }
  }

  @Test
  void transportRejectsInvalidAndOverflowingContentLengthWithoutEchoingHeader() throws Exception {
    // JDK 21 在返回响应前拒绝非法长度，无 body 可供客户端关闭；此路径只验证安全错误。
    for (String length : new String[] {"credential-secret", "999999999999999999999999"}) {
      try (Endpoint endpoint = new Endpoint(200, length, "application/json", "{", true)) {
        var error = assertThrows(OpenCliHubException.class, endpoint.client()::probeConnection);
        assertFalse(error.getMessage().contains(length));
        assertNull(error.getCause());
      }
    }
  }

  @Test
  void waitingForHeadersConsumesTheResponseBudget() throws Exception {
    // 控制 headers 放行时机：send 已消耗的时间必须从返回流预算中扣除，而非返回时重新计时。
    CountDownLatch headers = new CountDownLatch(1);
    try (Endpoint endpoint = new Endpoint(200, "100", "application/json", "{", true, headers);
        var workers = Executors.newVirtualThreadPerTaskExecutor()) {
      var opening =
          workers.submit(
              () ->
                  assertThrows(OpenCliHubException.class, endpoint.client(2000)::probeConnection));
      try {
        assertTrue(endpoint.requestSeen.await(1, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> opening.get(1200, TimeUnit.MILLISECONDS));
      } finally {
        headers.countDown();
      }
      assertTrue(hasTimeout(opening.get(1200, TimeUnit.MILLISECONDS)));
      assertEquals(-1, endpoint.peerRead.get(1200, TimeUnit.MILLISECONDS));

    } finally {
      headers.countDown();
    }
  }

  @Test
  void normalJsonAndErrorPreserveContracts() throws Exception {
    String json = "{\"success\":true,\"data\":[]}";
    try (Endpoint endpoint =
        new Endpoint(200, Integer.toString(json.length()), "application/json", json, false)) {
      endpoint.client().probeConnection();
    }
    try (Endpoint endpoint = new Endpoint(503, "4", "text/plain", "busy", false)) {
      var error =
          assertThrows(OpenCliHubException.class, () -> endpoint.client().probeConnection());
      assertEquals("OpenCLI Hub HTTP 503", error.getMessage());
      assertNull(error.getCause());
    }
  }

  @Test
  void requestTimeoutDoesNotBoundBodyReadAndJdkCloseUnblocksIt() throws Exception {
    // headers 和部分 JSON 已到达；request.timeout 失效后，只有主动 close 才能解除阻塞。
    CountDownLatch release = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (var workers = Executors.newVirtualThreadPerTaskExecutor();
        var http = HttpClient.newHttpClient()) {
      server.setExecutor(workers);
      server.createContext(
          "/stalled",
          exchange -> {
            try {
              exchange.getResponseHeaders().set("Content-Type", "application/json");
              exchange.sendResponseHeaders(200, 100);
              exchange.getResponseBody().write('{');
              exchange.getResponseBody().flush();
              release.await();
            } catch (InterruptedException exception) {
              Thread.currentThread().interrupt();
            } finally {
              exchange.close();
            }
          });
      server.start();
      var request =
          HttpRequest.newBuilder(
                  URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/stalled"))
              .timeout(Duration.ofMillis(500))
              .build();
      try (InputStream body =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream()).body()) {
        assertEquals('{', body.read());
        var reading =
            workers.submit(
                () -> {
                  try {
                    return body.read();
                  } catch (Exception exception) {
                    return -2;
                  }
                });
        assertThrows(TimeoutException.class, () -> reading.get(800, TimeUnit.MILLISECONDS));
        var closing =
            workers.submit(
                () -> {
                  body.close();
                  return null;
                });
        closing.get(1, TimeUnit.SECONDS);
        assertTrue(reading.get(1, TimeUnit.SECONDS) < 0);
      } finally {
        release.countDown();
      }
    } finally {
      release.countDown();
      server.stop(0);
    }
  }

  @Test
  void remoteErrorBodyAndInvalidDataNeverEchoIntoSafeFailure() throws Exception {
    // 真实 loopback 响应携带合成凭据 marker：公开消息只保留 HTTP 状态，异常链不出现 marker。
    String secret = "sk-live-loopback-9f3a2b";
    try (Endpoint endpoint =
        new Endpoint(502, Integer.toString(secret.length()), "text/plain", secret, false)) {
      OpenCliHubException error =
          assertThrows(OpenCliHubException.class, () -> endpoint.client().probeConnection());
      assertEquals("OpenCLI Hub HTTP 502", error.getMessage());
      assertNull(error.getCause());
      assertFalse(chainText(error).contains(secret));
    }

    String status = "sk-live-status-4c1d";
    String json = "{\"success\":true,\"data\":\"" + status + "\"}";
    try (Endpoint endpoint =
        new Endpoint(200, Integer.toString(json.length()), "application/json", json, false)) {
      OpenCliHubException error =
          assertThrows(OpenCliHubException.class, () -> endpoint.client().probeConnection());
      assertTrue(error.getMessage().contains("data must be an array"));
      assertNull(error.getCause());
      assertFalse(chainText(error).contains(status));
    }
  }

  private static boolean hasTimeout(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof HttpTimeoutException) {
        return true;
      }
    }
    return false;
  }

  private static String chainText(Throwable failure) {
    StringBuilder text = new StringBuilder();
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current.getMessage() != null) {
        text.append(current.getMessage()).append('\n');
      }
      for (Throwable suppressed : current.getSuppressed()) {
        if (suppressed.getMessage() != null) {
          text.append(suppressed.getMessage()).append('\n');
        }
      }
    }
    return text.toString();
  }

  private static PluginCredentialAccess fakeCredentialAccess(String apiKey) {
    PluginCredentialSnapshot snapshot =
        new PluginCredentialSnapshot(
            UUID.randomUUID(),
            "opencli",
            PluginCredentialKind.STATIC_KEY,
            null,
            null,
            0L,
            "{\"apiKey\":\"" + apiKey + "\"}");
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

  /** 原始本机 HTTP 服务可保留非法 headers，并直接观察客户端是否关闭 TCP 连接。 */
  private static final class Endpoint implements AutoCloseable {
    private final ServerSocket server = new ServerSocket();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient http = HttpClient.newHttpClient();
    private final Future<Integer> peerRead;
    private final CountDownLatch requestSeen = new CountDownLatch(1);
    private volatile Socket accepted;

    Endpoint(int status, String length, String type, String prefix, boolean stall)
        throws IOException {
      this(status, length, type, prefix, stall, new CountDownLatch(0));
    }

    Endpoint(
        int status,
        String length,
        String type,
        String prefix,
        boolean stall,
        CountDownLatch headers)
        throws IOException {
      server.bind(new InetSocketAddress("127.0.0.1", 0));
      peerRead =
          workers.submit(
              () -> {
                try (Socket socket = server.accept()) {
                  accepted = socket;
                  socket.setSoTimeout(4000);
                  var reader =
                      new BufferedReader(
                          new InputStreamReader(
                              socket.getInputStream(), StandardCharsets.US_ASCII));
                  while (!reader.readLine().isEmpty()) {
                    // 消费请求行及 headers；测试请求没有 body。
                  }
                  requestSeen.countDown();
                  headers.await();
                  String response =
                      "HTTP/1.1 "
                          + status
                          + " Test\r\nContent-Length: "
                          + length
                          + "\r\nContent-Type: "
                          + type
                          + "\r\nConnection: close\r\n\r\n"
                          + prefix;
                  socket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
                  socket.getOutputStream().flush();
                  return stall ? socket.getInputStream().read() : -1;
                }
              });
    }

    String origin() {
      return "http://127.0.0.1:" + server.getLocalPort();
    }

    OpenCliHubClient client() {
      return client(1000);
    }

    OpenCliHubClient client(long requestTimeoutMillis) {
      OpenCliSettings settings =
          new OpenCliSettings(true, origin(), 1000, (int) requestTimeoutMillis);
      PluginCredentialAccess credentials = fakeCredentialAccess("test-api-key");
      return OpenCliHubClientTestFixture.client(settings, credentials, http);
    }

    @Override
    public void close() throws IOException {
      server.close();
      if (accepted != null) {
        accepted.close();
      }
      http.close();
      workers.close();
    }
  }
}
