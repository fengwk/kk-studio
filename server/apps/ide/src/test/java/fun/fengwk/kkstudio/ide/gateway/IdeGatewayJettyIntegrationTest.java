package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.ConnectionIdentity;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUse;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseClient;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseView;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.gateway.IdeMuxHttpProtocol.Request;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections.Stream;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeEnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeIdeExchange;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeViewState;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Embedded Jetty ingress/owner coverage with a faithful duplex NodeMux stream bridge. */
class IdeGatewayJettyIntegrationTest {
  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID USER = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final UUID OWNER_NODE = UUID.randomUUID();
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-owner");
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(USER, StudioRole.USER);
  private static final StudioSessionDigest SESSION_DIGEST = new StudioSessionDigest("a".repeat(64));

  private static Server ingressServer;
  private static Server ownerServer;
  private static int ingressPort;
  private static int ownerPort;
  private static HttpClient http;
  private static IdeBrowserSessionRegistry sessions;
  private static IdeBrowserSessionHandler sessionHandler;
  private static IdeBootstrapTicketService tickets;
  private static IdeViewSnapshotStore.View view;
  private static String ideCookie;
  private static EnvironmentIdeStreams tunnels;
  private static MuxBridge muxBridge;
  private static EnvironmentOwnerRoutes ingressRoutes;
  private static SpaceAccess chatSpaceAccess;
  private static IdeBrowserUseClient browserUse;

  @BeforeAll
  static void startServers() throws Exception {
    StudioAccountService accounts = mock(StudioAccountService.class);
    when(accounts.authenticateByDigest(SESSION_DIGEST)).thenReturn(Optional.of(PRINCIPAL));
    ingressPort = reservePort();
    ownerPort = reservePort();
    String ingressOrigin = "http://127.0.0.1:" + ingressPort;
    sessions = new IdeBrowserSessionRegistry(accounts);
    view =
        new IdeViewSnapshotStore.View(
            VIEW,
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            1L,
            "/managed/dir",
            "/managed/workspace",
            IdeViewState.OPEN,
            false,
            false,
            null);
    IdeViewSnapshotStore snapshots =
        new IdeViewSnapshotStore(environmentId -> Optional.of(IDENTITY));
    snapshots.accept(IDENTITY, 1L, List.of(view));
    chatSpaceAccess = mock(SpaceAccess.class);
    when(chatSpaceAccess.canUseEnv(USER, ENV.value(), null)).thenReturn(true);
    IdeCommandTransport commandTransport = mock(IdeCommandTransport.class);
    when(commandTransport.connectionIdentity(ENV)).thenReturn(Optional.of(IDENTITY));
    IdeDataViewAuthorizer authorizer =
        new SessionIdeDataViewAuthorizer(sessions, snapshots, commandTransport, chatSpaceAccess);
    tickets = new IdeBootstrapTicketService();
    browserUse = mock(IdeBrowserUseClient.class);
    sessionHandler =
        new IdeBrowserSessionHandler(
            tickets,
            sessions,
            snapshots,
            commandTransport,
            new IdeBrowserUseAccess(browserUse),
            chatSpaceAccess);

    tunnels = mock(EnvironmentIdeStreams.class);
    muxBridge = new MuxBridge(OWNER_NODE);
    var fakeDaemon = new FakeEnvironmentIdeStream(IDENTITY);
    var daemon = mock(EnvironmentIdeStream.class);
    when(daemon.identity()).thenReturn(IDENTITY);
    when(daemon.open(any(IdeStreamOpen.class)))
        .thenAnswer(
            invocation -> {
              FakeIdeExchange exchange = fakeDaemon.open(invocation.getArgument(0));
              Thread.startVirtualThread(() -> respondAsDaemon(exchange));
              return exchange;
            });
    when(tunnels.local(ENV)).thenReturn(Optional.of(daemon));
    var authorization = mock(IdeStreamAuthorization.class);
    when(authorization.protect(eq(ENV), any(), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
    EnvironmentOwnerRoutes ownerRoutes = mock(EnvironmentOwnerRoutes.class);
    when(ownerRoutes.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(OWNER_NODE)));

    IdeRemoteDataPlaneForwarder ownerForwarder =
        new IdeRemoteDataPlaneForwarder(muxBridge.ownerConnections());
    IdeGatewayDataPlane ownerPlane =
        new IdeGatewayDataPlane(
            ownerRoutes,
            tunnels,
            authorizer,
            sessionHandler,
            ownerForwarder,
            new IdeGatewayOrigins(ingressOrigin),
            authorization) {
          @Override
          public void handleInternalDataPlane(
              EnvironmentId environmentId,
              UUID viewId,
              String rawPathAndQuery,
              HttpServletRequest request,
              HttpServletResponse response)
              throws IOException {
            if (rawPathAndQuery.startsWith("/__ide/")) {
              super.handleInternalDataPlane(
                  environmentId, viewId, rawPathAndQuery, request, response);
              return;
            }
            muxBridge.lastOrigin.set(request.getHeader("Origin"));
            assertNull(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE));
            super.handleInternalDataPlane(
                environmentId, viewId, rawPathAndQuery, request, response);
          }
        };

    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(
            ownerPlane, ownerRoutes, muxBridge.ownerConnections());
    controller.registerHandler();

    ingressRoutes = mock(EnvironmentOwnerRoutes.class);
    when(ingressRoutes.route(ENV))
        .thenAnswer(ignored -> Optional.of(ClusterOwnerRoute.remote(OWNER_NODE)));
    IdeRemoteDataPlaneForwarder ingressForwarder =
        new IdeRemoteDataPlaneForwarder(muxBridge.ingressConnections());
    IdeGatewayDataPlane ingressPlane =
        new IdeGatewayDataPlane(
            ingressRoutes,
            tunnels,
            authorizer,
            sessionHandler,
            ingressForwarder,
            new IdeGatewayOrigins(ingressOrigin),
            mock(IdeStreamAuthorization.class));

    ownerServer = new Server();
    ServerConnector ownerConnector = new ServerConnector(ownerServer);
    ownerConnector.setHost("127.0.0.1");
    ownerConnector.setPort(ownerPort);
    ownerServer.addConnector(ownerConnector);
    ServletContextHandler ownerContext = new ServletContextHandler();
    ownerContext.setContextPath("/");
    ownerContext.addServlet(new ServletHolder(new HttpServlet() {}), "/");
    ownerContext.addFilter(
        new FilterHolder(new IdeGatewayFilter(ownerPlane, new IdeGatewayOrigins(ingressOrigin))),
        "/*",
        EnumSet.of(DispatcherType.REQUEST));
    ownerServer.setHandler(ownerContext);
    ownerServer.start();
    assertEquals(ownerPort, ownerConnector.getLocalPort());

    ingressServer = new Server();
    ServerConnector ingressConnector = new ServerConnector(ingressServer);
    ingressConnector.setHost("127.0.0.1");
    ingressConnector.setPort(ingressPort);
    ingressServer.addConnector(ingressConnector);
    ServletContextHandler ingressContext = new ServletContextHandler();
    ingressContext.setContextPath("/");
    ingressContext.addServlet(new ServletHolder(new HttpServlet() {}), "/");
    ingressContext.addFilter(
        new FilterHolder(new IdeGatewayFilter(ingressPlane, new IdeGatewayOrigins(ingressOrigin))),
        "/*",
        EnumSet.of(DispatcherType.REQUEST));
    ingressServer.setHandler(ingressContext);
    ingressServer.start();
    assertEquals(ingressPort, ingressConnector.getLocalPort());
    ideCookie =
        sessions.open(
            new IdeBrowserSessionBinding(
                IDENTITY,
                VIEW.toString(),
                1L,
                "/managed/workspace",
                USER,
                null,
                SESSION_DIGEST,
                "http://127.0.0.1:" + ownerPort,
                ingressOrigin));
    http = HttpClient.newHttpClient();
  }

  private static void respondAsDaemon(FakeIdeExchange exchange) {
    try {
      var peer = exchange.fakeStream().peer();
      var body = new ByteArrayOutputStream();
      ByteBuffer chunk;
      while ((chunk = peer.read().toCompletableFuture().get(5, TimeUnit.SECONDS)) != null) {
        byte[] bytes = new byte[chunk.remaining()];
        chunk.get(bytes);
        body.writeBytes(bytes);
      }
      muxBridge.lastDaemonOpen.set(exchange.request());
      muxBridge.lastRequestBody.set(body.toByteArray());
      exchange.respond(
          FakeIdeExchange.response(
              201, Map.of("Location", List.of("/__kk/ide/view/" + VIEW + "/1/result"))));
      peer.write(ByteBuffer.wrap("owner-response".getBytes(StandardCharsets.UTF_8)))
          .toCompletableFuture()
          .get(5, TimeUnit.SECONDS);
      peer.endOutput();
    } catch (Exception error) {
      exchange.failResponse(new IOException("Test daemon exchange failed", error));
    }
  }

  private static int reservePort() throws IOException {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  @AfterAll
  static void stopServers() throws Exception {
    if (http != null) {
      http.close();
    }
    if (ingressServer != null) {
      ingressServer.stop();
    }
    if (ownerServer != null) {
      ownerServer.stop();
    }
    if (muxBridge != null) {
      muxBridge.close();
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {4, -1, 0})
  void twoNodeHttpStreamsBodyHeadersAndResponseOverMux(long contentLength) throws Exception {
    byte[] payload = contentLength == 0 ? new byte[0] : "body".getBytes(StandardCharsets.UTF_8);
    HttpRequest.BodyPublisher publisher =
        contentLength < 0
            ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(payload))
            : HttpRequest.BodyPublishers.ofByteArray(payload);
    assertEquals(contentLength, publisher.contentLength());
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:" + ingressPort + "/ide/" + ENV + "/" + VIEW + "/data/save"))
            .header("Origin", "http://127.0.0.1:" + ingressPort)
            .header(
                "Cookie",
                IdeGatewayConstants.SESSION_COOKIE_NAME
                    + "="
                    + ideCookie
                    + "; "
                    + StudioBrowserSession.COOKIE
                    + "=studio-login-must-not-forward")
            .header("Content-Type", "application/octet-stream")
            .POST(publisher)
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

    assertEquals(201, response.statusCode());
    assertEquals("owner-response", response.body());
    assertFalse(muxBridge.lastDaemonOpen.get().hasContentLength());
    assertArrayEquals(payload, muxBridge.lastRequestBody.get());
    assertEquals("http://127.0.0.1:" + ingressPort, muxBridge.lastOrigin.get());
    Request metadata = muxBridge.lastMetadata.get();
    assertEquals("POST", metadata.method());
    assertEquals("/data/save", metadata.pathAndQuery());
    assertEquals(List.of("kk_ide_session=" + ideCookie), metadata.headers().get("Cookie"));
    assertFalse(metadata.headers().containsKey(StudioBrowserSession.COOKIE));
    assertEquals(
        "/ide/" + ENV + "/" + VIEW + "/result",
        response.headers().firstValue("Location").orElseThrow());
  }

  @Test
  void nonOwnerBootstrapPreservesOwnerCookieAndLocation() throws Exception {
    String token =
        tickets.issue(
            IDENTITY,
            VIEW.toString(),
            1L,
            "/managed/workspace",
            USER,
            null,
            SESSION_DIGEST,
            "http://127.0.0.1:" + ownerPort,
            "http://127.0.0.1:" + ingressPort);
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + ingressPort
                        + "/ide/"
                        + ENV
                        + "/"
                        + VIEW
                        + "/__ide/bootstrap?token="
                        + token))
            .header("Sec-Fetch-Site", "same-site")
            .GET()
            .build();

    HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());

    assertEquals(303, response.statusCode());
    String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
    assertTrue(cookie.startsWith(IdeGatewayConstants.SESSION_COOKIE_NAME + "="));
    assertTrue(cookie.contains("HttpOnly"));
    assertTrue(cookie.contains("SameSite=Strict"));
    assertEquals(
        "/ide/" + ENV + "/" + VIEW + "/?workspace=%2Fmanaged%2Fworkspace",
        response.headers().firstValue("Location").orElseThrow());
    assertEquals(410, http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
    HttpRequest studioRequest =
        HttpRequest.newBuilder(
                URI.create(
                    request
                        .uri()
                        .toString()
                        .replace(":" + ingressPort + "/", ":" + ownerPort + "/")))
            .build();
    assertEquals(
        404, http.send(studioRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
  }

  @Test
  void nonOwnerSessionRenewalUsesStoredOwnerProof() throws Exception {
    String studioToken = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    IdeBrowserUse usage =
        new IdeBrowserUse(
            view.browserSessionId(),
            1L,
            List.of(new IdeBrowserUseView(ENV, VIEW, view.claimId(), view.bindingEpoch())),
            "A".repeat(43),
            UUID.randomUUID());
    when(browserUse.activeBoundProofs(
            new ConnectionIdentity(view.eventNodeId(), view.connectionId()),
            view.browserSessionId(),
            USER))
        .thenReturn(Optional.of(usage));
    HttpRequest request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + ingressPort
                        + "/ide/"
                        + ENV
                        + "/"
                        + VIEW
                        + "/__ide/session"))
            .header("Origin", "http://127.0.0.1:" + ownerPort)
            .header(
                "Cookie",
                IdeGatewayConstants.SESSION_COOKIE_NAME
                    + "="
                    + ideCookie
                    + "; "
                    + StudioBrowserSession.COOKIE
                    + "="
                    + studioToken)
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

    assertEquals(200, response.statusCode());
    assertTrue(response.body().contains("serverTime"));
    assertEquals(
        "http://127.0.0.1:" + ownerPort,
        response.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
    assertTrue(response.headers().firstValue("Set-Cookie").orElseThrow().contains("HttpOnly"));
    assertEquals(
        List.of("kk_ide_session=" + ideCookie),
        muxBridge.lastMetadata.get().headers().get("Cookie"));
    assertFalse(muxBridge.lastMetadata.get().headers().containsKey(StudioBrowserSession.COOKIE));
  }

  private static final class MuxBridge implements AutoCloseable {
    private final UUID owner;
    private final NodeMuxConnections ownerConnections = mock(NodeMuxConnections.class);
    private final NodeMuxConnections ingressConnections = mock(NodeMuxConnections.class);
    private final AtomicReference<NodeMuxConnections.Incoming> ownerHandler =
        new AtomicReference<>();
    private final AtomicReference<Request> lastMetadata = new AtomicReference<>();
    private final AtomicReference<byte[]> lastRequestBody = new AtomicReference<>();
    private final AtomicReference<IdeStreamOpen> lastDaemonOpen = new AtomicReference<>();
    private final AtomicReference<String> lastOrigin = new AtomicReference<>();
    private final AtomicReference<Wire> activeWire = new AtomicReference<>();

    private MuxBridge(UUID owner) throws IOException {
      this.owner = owner;
      doAnswer(
              invocation -> {
                ownerHandler.set(invocation.getArgument(1));
                return null;
              })
          .when(ownerConnections)
          .register(eq("ide-http"), any(NodeMuxConnections.Incoming.class));
      doAnswer(invocation -> open(invocation.getArgument(0), invocation.getArgument(3)))
          .when(ingressConnections)
          .open(any(UUID.class), eq("ide-http"), eq(1), any(byte[].class), any(Duration.class));
    }

    private NodeMuxConnections ownerConnections() {
      return ownerConnections;
    }

    private NodeMuxConnections ingressConnections() {
      return ingressConnections;
    }

    private Stream open(UUID peer, byte[] parameters) throws Exception {
      if (!owner.equals(peer)) {
        throw new IOException("Unexpected NodeMux peer");
      }
      Request metadata = IdeMuxHttpProtocol.decodeRequest(parameters);
      lastMetadata.set(metadata);
      Wire wire = new Wire(parameters);
      activeWire.set(wire);
      Thread.startVirtualThread(
          () -> {
            try (Stream stream = wire.ownerStream) {
              ownerHandler.get().handle(peer, stream);
            } catch (Exception error) {
              wire.failure.set(error);
              wire.close();
            }
          });
      return wire.ingressStream;
    }

    @Override
    public void close() {
      Wire wire = activeWire.getAndSet(null);
      if (wire != null) {
        wire.close();
      }
    }

    private static void closeQuietly(AutoCloseable closeable) {
      try {
        closeable.close();
      } catch (Exception ignored) {
      }
    }

    private static final class Wire implements AutoCloseable {
      private final PipedInputStream ownerInput = new PipedInputStream(64 * 1024);
      private final PipedOutputStream ingressOutput;
      private final PipedInputStream ingressInput = new PipedInputStream(64 * 1024);
      private final PipedOutputStream ownerOutput;
      private final CountDownLatch acknowledged = new CountDownLatch(1);
      private final AtomicReference<Exception> failure = new AtomicReference<>();
      private final MuxStream ingressMux = mock(MuxStream.class);
      private final MuxStream ownerMux = mock(MuxStream.class);
      private final Stream ingressStream = mock(Stream.class);
      private final Stream ownerStream = mock(Stream.class);

      private Wire(byte[] parameters) throws IOException {
        ingressOutput = new PipedOutputStream(ownerInput);
        ownerOutput = new PipedOutputStream(ingressInput);
        when(ingressMux.input()).thenReturn(ingressInput);
        when(ingressMux.output()).thenReturn(ingressOutput);
        when(ownerMux.input()).thenReturn(ownerInput);
        when(ownerMux.output()).thenReturn(ownerOutput);
        when(ownerMux.parameters()).thenReturn(parameters);
        doAnswer(
                invocation -> {
                  acknowledged.countDown();
                  return null;
                })
            .when(ownerMux)
            .acknowledge(any(byte[].class));
        doAnswer(
                invocation -> {
                  if (!acknowledged.await(10, TimeUnit.SECONDS)) {
                    throw new IOException("NodeMux acknowledgment timeout");
                  }
                  Exception error = failure.get();
                  if (error != null) {
                    throw new IOException("owner stream failed", error);
                  }
                  return new byte[0];
                })
            .when(ingressMux)
            .awaitAcknowledgment();
        when(ingressStream.mux()).thenReturn(ingressMux);
        when(ownerStream.mux()).thenReturn(ownerMux);
        doAnswer(
                invocation -> {
                  close();
                  return null;
                })
            .when(ingressStream)
            .close();
      }

      @Override
      public void close() {
        closeQuietly(ingressOutput);
        closeQuietly(ownerInput);
        closeQuietly(ownerOutput);
        closeQuietly(ingressInput);
      }
    }
  }
}
