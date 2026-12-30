package fun.fengwk.kkstudio.platform.daemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 意图：官方发布传输只接受 HTTPS 官方 GitHub 主机，其它方案/主机（含形似 githubusercontent 的伪造域）必须被拒绝， 避免受管更新被重定向到任意地址。 */
class OfficialReleaseHttpTest {

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void stalledBodyClosesOnDeadlineOrInterrupt(boolean interrupt) throws Exception {
    try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      server.setSoTimeout(3000);
      URI local = URI.create("http://127.0.0.1:" + server.getLocalPort());
      var received = new CountDownLatch(1);
      var http =
          new OfficialReleaseHttp(
              Duration.ofSeconds(interrupt ? 10 : 1),
              request -> {
                var response =
                    client.send(
                        HttpRequest.newBuilder(request, (k, v) -> true).uri(local).build(),
                        HttpResponse.BodyHandlers.ofInputStream());
                received.countDown();
                return response;
              });
      var result =
          new FutureTask<Boolean>(
              () -> {
                assertTrue(http.get("https://github.com/releases", 2).isEmpty());
                return Thread.currentThread().isInterrupted();
              });
      Thread caller = Thread.startVirtualThread(result);
      try (var socket = server.accept()) {
        respond(socket, "a");
        assertTrue(received.await(3, TimeUnit.SECONDS));
        if (interrupt) {
          caller.interrupt();
        }
        assertEquals(interrupt, result.get(3, TimeUnit.SECONDS));
        assertEquals(-1, socket.getInputStream().read());
      } finally {
        caller.interrupt();
      }
      var next = new FutureTask<>(() -> http.get("https://github.com/releases", 2));
      Thread.startVirtualThread(next);
      try (var socket = server.accept()) {
        respond(socket, "ab");
        assertEquals(
            "ab",
            new String(next.get(3, TimeUnit.SECONDS).orElseThrow(), StandardCharsets.US_ASCII));
      }
    }
  }

  private static void respond(Socket socket, String body) throws IOException {
    socket.setSoTimeout(3000);
    var headers =
        new BufferedReader(
            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    while (!headers.readLine().isEmpty()) {
      // Consume request headers.
    }
    socket
        .getOutputStream()
        .write(
            ("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n" + body)
                .getBytes(StandardCharsets.US_ASCII));
  }

  @Test
  void closesNonOkBodyWithoutReadingIt() throws IOException {
    AtomicBoolean closed = new AtomicBoolean();
    InputStream body =
        new InputStream() {
          @Override
          public int read() {
            throw new AssertionError("non-200 body must not be read");
          }

          @Override
          public void close() {
            closed.set(true);
          }
        };

    assertTrue(OfficialReleaseHttp.readResponse(404, body, 1024).isEmpty());
    assertTrue(closed.get());
  }

  @Test
  void allowsOfficialHttpsHosts() {
    assertTrue(OfficialReleaseHttp.isAllowed(URI.create("https://github.com/fengwk/kk-studio")));
    assertTrue(
        OfficialReleaseHttp.isAllowed(
            URI.create("https://objects.githubusercontent.com/some/path")));
    assertTrue(OfficialReleaseHttp.isAllowed(URI.create("https://api.github.com/repos")));
  }

  @Test
  void rejectsNonOfficialOrInsecureTargets() {
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("http://github.com/fengwk/kk-studio")));
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("https://evil.example/kk-studio.jar")));
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("https://githubusercontent.com.evil.io")));
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("https://notgithub.com")));
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("file:///etc/passwd")));
    assertFalse(OfficialReleaseHttp.isAllowed(URI.create("https:///no-host")));
  }

  @Test
  void parseAllowedThrowsForDisallowedUrl() {
    assertThrows(
        IllegalArgumentException.class,
        () -> OfficialReleaseHttp.parseAllowed("https://evil.example/kk-studio.jar"));
  }
}
