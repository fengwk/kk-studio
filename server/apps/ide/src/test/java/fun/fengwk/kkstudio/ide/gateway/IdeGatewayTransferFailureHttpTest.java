package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamHeader;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 真实 HTTP 服务器上的 IDE 响应体截断行为：上游中途断开必须让客户端读取失败，未提交时仍返回网关错误。 */
class IdeGatewayTransferFailureHttpTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");
  private static final String RAW_PATH = "/src/app.ts?workspace=%2Fworkspace";
  private static final byte[] PARTIAL_BODY = new byte[64 * 1024];

  private Server server;

  @AfterEach
  void stopServer() throws Exception {
    if (server != null) {
      server.stop();
    }
  }

  @Test
  void localTunnelBodyFailureAfterCommitAbortsClientRead() throws Exception {
    EnvironmentIdeStream.Exchange exchange = mock(EnvironmentIdeStream.Exchange.class);
    when(exchange.readResponse()).thenReturn(responseHeaders());
    when(exchange.endOutput()).thenReturn(CompletableFuture.completedFuture(null));
    when(exchange.read())
        .thenReturn(CompletableFuture.completedFuture(ByteBuffer.wrap(PARTIAL_BODY)))
        .thenReturn(CompletableFuture.failedFuture(new IOException("daemon stream reset")));

    int port =
        startServer(
            servletCalling(
                (request, response) ->
                    localDataPlane(exchange, "http://127.0.0.1:" + portOf())
                        .handleBrowserTraffic(ENV, VIEW, RAW_PATH, request, response)));

    assertThrows(IOException.class, () -> readFully(port));
  }

  @Test
  void localTunnelFailureBeforeCommitSendsBadGateway() throws Exception {
    EnvironmentIdeStream.Exchange exchange = mock(EnvironmentIdeStream.Exchange.class);
    when(exchange.readResponse()).thenReturn(responseHeaders());
    when(exchange.endOutput()).thenReturn(CompletableFuture.completedFuture(null));
    when(exchange.read())
        .thenReturn(CompletableFuture.failedFuture(new IOException("daemon stream reset")));

    int port =
        startServer(
            servletCalling(
                (request, response) ->
                    localDataPlane(exchange, "http://127.0.0.1:" + portOf())
                        .handleBrowserTraffic(ENV, VIEW, RAW_PATH, request, response)));

    assertEquals(502, readFully(port).statusCode());
  }

  @Test
  void remoteForwarderBodyFailureAfterCommitAbortsClientRead() throws Exception {
    int port = startServer(remoteServlet(failingMuxInput(true)));

    assertThrows(IOException.class, () -> readFully(port));
  }

  @Test
  void remoteForwarderFailureBeforeCommitSendsServiceUnavailable() throws Exception {
    int port = startServer(remoteServlet(failingMuxInput(false)));

    assertEquals(503, readFully(port).statusCode());
  }

  private int portOf() {
    return ((ServerConnector) server.getConnectors()[0]).getLocalPort();
  }

  private static IdeGatewayDataPlane localDataPlane(
      EnvironmentIdeStream.Exchange exchange, String configuredOrigin) throws IOException {
    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    EnvironmentIdeStream tunnel = mock(EnvironmentIdeStream.class);
    when(tunnel.identity()).thenReturn(IDENTITY);
    when(tunnel.open(any())).thenReturn(exchange);
    EnvironmentIdeStreams tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));
    IdeDataViewAuthorizer authorizer = mock(IdeDataViewAuthorizer.class);
    when(authorizer.authorize(any(), any(), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));
    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    when(sessionHandler.provenSession(any(), any(), any()))
        .thenReturn(
            Optional.of(
                new IdeBrowserSessionBinding(
                    IDENTITY,
                    VIEW.toString(),
                    1L,
                    "/workspace",
                    USER_ID,
                    null,
                    new StudioSessionDigest("a".repeat(64)),
                    "http://localhost:8080",
                    "http://localhost")));
    IdeStreamAuthorization streamAuthorization = mock(IdeStreamAuthorization.class);
    when(streamAuthorization.protect(any(), any(), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    IdeGatewayOrigins origins = mock(IdeGatewayOrigins.class);
    when(origins.configuredOrigin()).thenReturn(configuredOrigin);
    return new IdeGatewayDataPlane(
        registry,
        tunnels,
        authorizer,
        sessionHandler,
        mock(IdeRemoteDataPlaneForwarder.class),
        origins,
        streamAuthorization);
  }

  private static IdeStreamResponse responseHeaders() {
    return IdeStreamResponse.newBuilder()
        .setStatus(200)
        .addHeaders(IdeStreamHeader.newBuilder().setName("Content-Type").addValues("text/plain"))
        .build();
  }

  private static HttpServlet remoteServlet(InputStream muxInput) throws IOException {
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    MuxStream mux = mock(MuxStream.class);
    when(mux.input()).thenReturn(muxInput);
    when(mux.output()).thenReturn(new ByteArrayOutputStream());
    NodeMuxConnections.Stream stream = mock(NodeMuxConnections.Stream.class);
    when(stream.mux()).thenReturn(mux);
    when(connections.open(any(), anyString(), eq(1), any(byte[].class), any(Duration.class)))
        .thenReturn(stream);
    IdeRemoteDataPlaneForwarder forwarder = new IdeRemoteDataPlaneForwarder(connections);
    return servletCalling(
        (request, response) ->
            forwarder.forwardDataHttp(
                request,
                response,
                ClusterOwnerRoute.local(UUID.randomUUID()),
                ENV,
                VIEW,
                RAW_PATH));
  }

  private static InputStream failingMuxInput(boolean writeBodyBeforeFailure) {
    ByteArrayOutputStream headerBytes = new ByteArrayOutputStream();
    try {
      IdeMuxHttpProtocol.writeResponse(
          new DataOutputStream(headerBytes), 200, Map.of("Content-Type", List.of("text/plain")));
    } catch (IOException impossible) {
      throw new IllegalStateException(impossible);
    }
    byte[] header = headerBytes.toByteArray();
    byte[] prefix = new byte[header.length + (writeBodyBeforeFailure ? PARTIAL_BODY.length : 0)];
    System.arraycopy(header, 0, prefix, 0, header.length);
    if (writeBodyBeforeFailure) {
      System.arraycopy(PARTIAL_BODY, 0, prefix, header.length, PARTIAL_BODY.length);
    }
    return new InputStream() {
      private int offset;

      @Override
      public int read() throws IOException {
        byte[] one = new byte[1];
        int count = read(one, 0, 1);
        return count < 0 ? -1 : one[0] & 0xff;
      }

      @Override
      public int read(byte[] buffer, int off, int length) throws IOException {
        if (offset < prefix.length) {
          int count = Math.min(length, prefix.length - offset);
          System.arraycopy(prefix, offset, buffer, off, count);
          offset += count;
          return count;
        }
        throw new IOException("owner mux stream reset");
      }
    };
  }

  private int startServer(HttpServlet servlet) throws Exception {
    server = new Server();
    ServerConnector connector = new ServerConnector(server);
    connector.setHost("127.0.0.1");
    connector.setPort(0);
    server.addConnector(connector);
    ServletContextHandler context = new ServletContextHandler("/ide");
    context.addServlet(new ServletHolder(servlet), "/*");
    server.setHandler(context);
    server.start();
    return connector.getLocalPort();
  }

  private interface HandlerCall {
    void run(HttpServletRequest request, HttpServletResponse response) throws Exception;
  }

  private static HttpServlet servletCalling(HandlerCall call) {
    return new HttpServlet() {
      @Override
      protected void doGet(HttpServletRequest request, HttpServletResponse response)
          throws IOException {
        try {
          call.run(request, response);
        } catch (IOException error) {
          throw error;
        } catch (Exception error) {
          throw new IOException(error);
        }
      }
    };
  }

  private HttpResponse<byte[]> readFully(int port) throws IOException, InterruptedException {
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ide" + RAW_PATH))
            .header("Sec-Fetch-Site", "same-origin")
            .timeout(Duration.ofSeconds(5))
            .GET()
            .build();
    return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
  }
}
