package fun.fengwk.kkstudio.platform.catalog.modelcatalog;

import static fun.fengwk.kkstudio.platform.catalog.modelcatalog.ModelCatalogFixtures.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import fun.fengwk.kkstudio.platform.settings.SystemNetworkConfiguration;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 固定端点与响应上限的本地边界；真实主机访问不在单元测试中发起。 */
class ModelsDevCatalogTransportTest {

  @Test
  void pinsHttpsEndpointsTimeoutAndResponseLimit() {
    assertEquals(
        URI.create("https://models.dev/experimental/v2.0/api.json"),
        ModelsDevCatalogTransport.ENDPOINT);
    assertEquals(Duration.ofSeconds(20), ModelsDevCatalogTransport.TIMEOUT);
    assertEquals(32 * 1024 * 1024, ModelsDevCatalogTransport.MAX_BYTES);
  }

  @Test
  @ResourceLock("jvm-proxy-selector")
  void injectsSystemProxySelectorEvenWhenTransportIsRegisteredFirst() {
    ProxySelector previous = ProxySelector.getDefault();
    try (var context = new AnnotationConfigApplicationContext()) {
      // 原先按此顺序提前创建客户端，隐式捕获的是安装系统代理前的 JVM 默认值。
      context.register(ModelsDevCatalogTransport.class, SystemNetworkConfiguration.class);
      context.registerBean(SystemSettingsSnapshot.class, () -> mock(SystemSettingsSnapshot.class));
      context.registerBean(
          "otherProxySelector", ProxySelector.class, () -> HttpClient.Builder.NO_PROXY);
      context.refresh();

      var transport = context.getBean(ModelsDevCatalogTransport.class);
      var client = (HttpClient) ReflectionTestUtils.getField(transport, "httpClient");
      assertSame(context.getBean("systemProxySelector"), client.proxy().orElse(null));
    }
    assertSame(previous, ProxySelector.getDefault());
  }

  @Test
  void stalledBodyClosesConnectionAndFailsSingleFlightBeforeRetry() throws Exception {
    var partialBodySent = new CountDownLatch(1);
    byte[] json = resource("service.json").getBytes(StandardCharsets.UTF_8);
    try (var worker = Executors.newSingleThreadExecutor();
        var server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
      server.setSoTimeout(7000);
      var exchange =
          worker.submit(
              () -> {
                try (var socket = server.accept()) {
                  var request = readRequest(socket);
                  writeResponse(socket, json.length, new byte[] {'{'});
                  partialBodySent.countDown();
                  // 不发送剩余正文；只有客户端关闭不完整的响应，才能在这里读到 EOF。
                  assertEquals(-1, request.read());
                }
                try (var socket = server.accept()) {
                  readRequest(socket);
                  writeResponse(socket, json.length, json);
                }
                return null;
              });
      var transport =
          new ModelsDevCatalogTransport(
              HttpClient.Builder.NO_PROXY,
              URI.create("http://127.0.0.1:" + server.getLocalPort() + "/"),
              Duration.ofSeconds(2));
      try {
        var catalog = new ModelCatalogService(transport, new ModelsDevCatalogParser());
        assertTrue(catalog.refresh().isLoading());
        var state = ReflectionTestUtils.getField(catalog, "state");
        var load = (CompletableFuture<?>) ReflectionTestUtils.getField(state, "load");
        assertTrue(partialBodySent.await(5, TimeUnit.SECONDS));

        // 原先 JDK timeout 在响应头到达后失效，load.get 会先达到测试等待上限。
        var failure = assertThrows(ExecutionException.class, () -> load.get(4, TimeUnit.SECONDS));
        assertInstanceOf(ModelCatalogFetchException.class, failure.getCause());
        assertEquals("models.dev request timed out", failure.getCause().getMessage());

        var retried = catalog.page(null, null, 20);
        assertNull(retried.getError());
        assertEquals(5, retried.getItems().size());
        exchange.get(5, TimeUnit.SECONDS);
      } finally {
        transport.close();
      }
    }
  }

  private static BufferedReader readRequest(Socket socket) throws IOException {
    socket.setSoTimeout(7000);
    var request =
        new BufferedReader(
            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    String line;
    while ((line = request.readLine()) != null && !line.isEmpty()) {
      // 等待请求头结束；GET 没有正文。
    }
    return request;
  }

  private static void writeResponse(Socket socket, int contentLength, byte[] body)
      throws IOException {
    var output = socket.getOutputStream();
    output.write(
        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + contentLength
                + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
    output.write(body);
    output.flush();
  }

  @Test
  void rejectsResponseAboveThirtyTwoMiB() {
    InputStream oversize =
        new InputStream() {
          private long remaining = ModelsDevCatalogTransport.MAX_BYTES + 1L;

          @Override
          public int read() {
            throw new UnsupportedOperationException();
          }

          @Override
          public int read(byte[] buffer, int offset, int length) {
            if (remaining <= 0) {
              return -1;
            }
            int count = (int) Math.min(length, remaining);
            Arrays.fill(buffer, offset, offset + count, (byte) 'x');
            remaining -= count;
            return count;
          }
        };

    assertThrows(
        ModelCatalogFetchException.class, () -> ModelsDevCatalogTransport.readBounded(oversize));
  }

  @Test
  void acceptsResponseAtThirtyTwoMiB() throws IOException {
    InputStream exact =
        new InputStream() {
          private long remaining = ModelsDevCatalogTransport.MAX_BYTES;

          @Override
          public int read() {
            throw new UnsupportedOperationException();
          }

          @Override
          public int read(byte[] buffer, int offset, int length) {
            if (remaining <= 0) {
              return -1;
            }
            int count = (int) Math.min(length, remaining);
            Arrays.fill(buffer, offset, offset + count, (byte) 'x');
            remaining -= count;
            return count;
          }
        };

    assertEquals(
        ModelsDevCatalogTransport.MAX_BYTES, ModelsDevCatalogTransport.readBounded(exact).length());
  }
}
