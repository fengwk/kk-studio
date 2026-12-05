package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeEnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeEnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeIdeExchange;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

class IdeGatewayDataPlaneTest {

  private static final EnvironmentId ENV =
      EnvironmentId.parse("11111111-1111-1111-1111-111111111111");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final UUID USER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
  private static final StudioPrincipal PRINCIPAL =
      new StudioPrincipal(USER_ID, "test", StudioRole.USER);
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");

  private final IdeStudioSessionMonitor sessionMonitor = mock(IdeStudioSessionMonitor.class);
  private final IdeStreamAuthorization streamAuthorization = mock(IdeStreamAuthorization.class);

  @BeforeEach
  void returnUnwrappedExchangeFromStreamAuthorization() {
    when(streamAuthorization.protect(any(), any(), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
  }

  @Test
  void rejectsCrossSiteOrUnsafePath() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest crossSiteReq = browserRequest();
    when(crossSiteReq.getMethod()).thenReturn("GET");
    when(crossSiteReq.getHeader("Sec-Fetch-Site")).thenReturn("cross-site");
    HttpServletResponse crossSiteRes = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/index.html", crossSiteReq, crossSiteRes);
    verify(crossSiteRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest unsafeReq = browserRequest();
    when(unsafeReq.getMethod()).thenReturn("GET");
    when(unsafeReq.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    HttpServletResponse unsafeRes = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/../secret", unsafeReq, unsafeRes);
    verify(unsafeRes).sendError(HttpServletResponse.SC_BAD_REQUEST);
  }

  @Test
  void rejectsMismatchedAccountAtLocalAndOwnerDataPlanes() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.belongsToUser(any(), any(), any(), any())).thenReturn(false);
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            new FakeEnvironmentIdeStreams(),
            authorizer,
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);
    HttpServletRequest request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(request.getHeader("Cookie")).thenReturn("kk_ide_session=bound-to-another-user");
    HttpServletResponse response = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/index.html", request, response);

    verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletResponse ownerResponse = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/index.html", browserRequest(), ownerResponse);
    verify(ownerResponse).sendError(HttpServletResponse.SC_FORBIDDEN);
  }

  @Test
  void routesToRemoteWhenNotLocal() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterOwnerRoute remoteRoute =
        ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("http://192.168.1.10:8080"));
    when(registry.route(ENV)).thenReturn(Optional.of(remoteRoute));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = mock(IdeDataViewAuthorizer.class);
    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/index.html", req, res);
    verify(forwarder).forwardDataHttp(req, res, remoteRoute, ENV, VIEW, "/index.html");
    verify(authorizer, never()).authorize(any(), any(), any());
  }

  @Test
  void localHttpDispatchSuccess() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    ClusterOwnerRoute localRoute = ClusterOwnerRoute.local(UUID.randomUUID());
    when(registry.route(ENV)).thenReturn(Optional.of(localRoute));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getQueryString()).thenReturn("workspace=%2Fworkspace");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(req.getContentLengthLong()).thenReturn(4L);

    ByteArrayInputStream in = new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8));
    ServletInputStream servletIn =
        new ServletInputStream() {
          @Override
          public boolean isFinished() {
            return in.available() == 0;
          }

          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setReadListener(ReadListener readListener) {}

          @Override
          public int read() {
            return in.read();
          }
        };
    when(req.getInputStream()).thenReturn(servletIn);

    HttpServletResponse res = mock(HttpServletResponse.class);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ServletOutputStream servletOut =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener writeListener) {}

          @Override
          public void write(int b) {
            out.write(b);
          }
        };
    when(res.getOutputStream()).thenReturn(servletOut);

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              exchange.respond(
                  FakeIdeExchange.response(200, Map.of("Content-Type", List.of("text/plain"))));
              exchange
                  .fakeStream()
                  .peer()
                  .write(ByteBuffer.wrap("daemon-response".getBytes(StandardCharsets.UTF_8)))
                  .toCompletableFuture()
                  .join();
              // 半关闭只负责让网关读到 EOF；网关随即关闭交换，不能等它的完成结果。
              exchange.fakeStream().peer().endOutput();
            });

    String rawPathAndQuery = "/src/app.ts?workspace=%2Fworkspace";
    dataPlane.handleBrowserTraffic(ENV, VIEW, rawPathAndQuery, req, res);
    awaitDaemonSide(daemonSide);

    assertEquals(rawPathAndQuery, tunnel.exchanges().getFirst().request().getPathAndQuery());
    verify(res).setStatus(200);
    verify(res).addHeader("Content-Type", "text/plain");
    assertEquals("daemon-response", out.toString(StandardCharsets.UTF_8));
  }

  @Test
  void localHttpLargeResponseStreamingBoundedMemory() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());

    AtomicInteger bytesReceived = new AtomicInteger();
    HttpServletResponse res = mock(HttpServletResponse.class);
    ServletOutputStream slowOut =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener writeListener) {}

          @Override
          public void write(int b) {
            bytesReceived.incrementAndGet();
          }

          @Override
          public void write(byte[] b, int off, int len) {
            bytesReceived.addAndGet(len);
            try {
              Thread.sleep(1); // simulate slow consumer
            } catch (InterruptedException ignored) {
            }
          }
        };
    when(res.getOutputStream()).thenReturn(slowOut);

    int totalChunks = 50;
    int chunkSize = 16 * 1024; // 800 KB total
    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              exchange.respond(
                  FakeIdeExchange.response(
                      200, Map.of("Content-Type", List.of("application/octet-stream"))));
              byte[] chunk = new byte[chunkSize];
              for (int i = 0; i < totalChunks; i++) {
                exchange
                    .fakeStream()
                    .peer()
                    .write(ByteBuffer.wrap(chunk))
                    .toCompletableFuture()
                    .join();
              }
              // 半关闭只负责让网关读到 EOF，不能等它的完成结果。
              exchange.fakeStream().peer().endOutput();
            });

    String rawPathAndQuery = "/large-file.bin?workspace=%2Fworkspace";
    dataPlane.handleBrowserTraffic(ENV, VIEW, rawPathAndQuery, req, res);
    awaitDaemonSide(daemonSide);

    assertEquals(rawPathAndQuery, tunnel.exchanges().getFirst().request().getPathAndQuery());
    assertEquals(totalChunks * chunkSize, bytesReceived.get());
  }

  @Test
  void localWebSocketNon200ReturnsStatusOnly() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getHeader("Connection")).thenReturn("Upgrade");
    when(req.getHeader("Upgrade")).thenReturn("websocket");
    when(req.getHeader("Sec-WebSocket-Version")).thenReturn("13");
    when(req.getHeader("Sec-WebSocket-Key")).thenReturn("dGhlIHNhbXBsZSBub25jZQ==");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
    when(req.getScheme()).thenReturn("http");
    when(req.getServerName()).thenReturn("localhost");
    when(req.getServerPort()).thenReturn(80);
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());

    HttpServletResponse res = mock(HttpServletResponse.class);

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            // Daemon rejects with 409 Conflict
            exchange -> exchange.respond(FakeIdeExchange.response(409, Map.of())));

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/ws", req, res);
    awaitDaemonSide(daemonSide);

    verify(res).sendError(409);
  }

  @Test
  void localHttpApplicationRejectionPreservesStatusAndHeaders() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    FakeEnvironmentIdeStreams streams = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream stream = streams.register(IDENTITY);
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            streams,
            browserAuthorizer(),
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getContextPath()).thenReturn("");
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse response = mock(HttpServletResponse.class);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    ServletOutputStream output =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener listener) {}

          @Override
          public void write(int value) {
            body.write(value);
          }
        };
    when(response.getOutputStream()).thenReturn(output);

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            stream,
            exchange -> {
              exchange.respond(
                  FakeIdeExchange.response(418, Map.of("X-Rejection", List.of("app"))));
              exchange.fakeStream().peer().endOutput();
            });
    dataPlane.handleBrowserTraffic(ENV, VIEW, "/rejected", request, response);
    awaitDaemonSide(daemonSide);

    verify(response).setStatus(418);
    verify(response).addHeader("X-Rejection", "app");
    assertEquals(0, body.size());
  }

  @Test
  void localHttpPartialContentPreservesStatusHeadersAndBody() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    FakeEnvironmentIdeStreams streams = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream stream = streams.register(IDENTITY);
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            streams,
            browserAuthorizer(),
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getContextPath()).thenReturn("");
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(request.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse response = mock(HttpServletResponse.class);
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    ServletOutputStream output =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener listener) {}

          @Override
          public void write(int value) {
            body.write(value);
          }
        };
    when(response.getOutputStream()).thenReturn(output);

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            stream,
            exchange -> {
              exchange.respond(
                  FakeIdeExchange.response(206, Map.of("Content-Range", List.of("bytes 1-2/4"))));
              exchange
                  .fakeStream()
                  .peer()
                  .write(ByteBuffer.wrap("bc".getBytes(StandardCharsets.UTF_8)))
                  .toCompletableFuture()
                  .join();
              exchange.fakeStream().peer().endOutput().toCompletableFuture().join();
            });
    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", request, response);
    awaitDaemonSide(daemonSide);

    verify(response).setStatus(206);
    verify(response).addHeader("Content-Range", "bytes 1-2/4");
    assertEquals("bc", body.toString(StandardCharsets.UTF_8));
  }

  @Test
  void bootstrapAndSessionRouting() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    HttpServletResponse res = mock(HttpServletResponse.class);

    // 1. Bootstrap: No route -> 503
    when(registry.route(ENV)).thenReturn(Optional.empty());
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=123", req, res);
    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

    // 2. Bootstrap: Remote route -> forwardManagementHttp
    ClusterOwnerRoute remote =
        ClusterOwnerRoute.remote(UUID.randomUUID(), URI.create("http://127.0.0.1:8080"));
    when(registry.route(ENV)).thenReturn(Optional.of(remote));
    HttpServletResponse resRemote = mock(HttpServletResponse.class);
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=123", req, resRemote);
    verify(forwarder)
        .forwardManagementHttp(
            req,
            resRemote,
            remote,
            ENV,
            VIEW,
            IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=123");

    // 3. Bootstrap: Local route -> browserSessionHandler.handleBootstrap
    ClusterOwnerRoute local = ClusterOwnerRoute.local(UUID.randomUUID());
    when(registry.route(ENV)).thenReturn(Optional.of(local));
    HttpServletResponse resLocal = mock(HttpServletResponse.class);
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=123", req, resLocal);
    verify(sessionHandler).handleBootstrap(ENV, VIEW, req, resLocal);

    // 4. Session: No route -> 503
    when(req.getMethod()).thenReturn("GET");
    when(registry.route(ENV)).thenReturn(Optional.empty());
    HttpServletResponse resSessionNoRoute = mock(HttpServletResponse.class);
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, req, resSessionNoRoute);
    verify(resSessionNoRoute).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

    // 5. Session: Remote route -> forwardManagementHttp
    when(registry.route(ENV)).thenReturn(Optional.of(remote));
    HttpServletResponse resSessionRemote = mock(HttpServletResponse.class);
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, req, resSessionRemote);
    verify(forwarder)
        .forwardManagementHttp(
            req, resSessionRemote, remote, ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT);

    // 6. Session: Local route -> browserSessionHandler.handleSession
    when(registry.route(ENV)).thenReturn(Optional.of(local));
    HttpServletResponse resSessionLocal = mock(HttpServletResponse.class);
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, req, resSessionLocal);
    verify(sessionHandler).handleSession(ENV, VIEW, req, resSessionLocal);
  }

  @Test
  void internalDataPlaneEndpointsAndValidations() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    HttpServletResponse res = mock(HttpServletResponse.class);

    // 1. Internal bootstrap
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=t", req, res);
    verify(sessionHandler).handleBootstrap(ENV, VIEW, req, res);

    // 2. Internal session
    HttpServletResponse res2 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, IdeGatewayConstants.SESSION_ENDPOINT, req, res2);
    verify(sessionHandler).handleSession(ENV, VIEW, req, res2);

    // 3. Internal unsafe path -> 400
    HttpServletResponse res3 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/../unsafe", req, res3);
    verify(res3).sendError(HttpServletResponse.SC_BAD_REQUEST);

    // 4. Unauthorized -> 401
    when(authorizer.authorize(any(), any(), any())).thenReturn(Optional.empty());
    HttpServletResponse res4 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/safe", req, res4);
    verify(res4).sendError(HttpServletResponse.SC_UNAUTHORIZED);

    // 5. Forbidden workspace -> 403
    when(authorizer.authorize(any(), any(), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));
    when(req.getQueryString()).thenReturn("workspace=%2Fforbidden");
    HttpServletResponse res5 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/safe?workspace=%2Fforbidden", req, res5);
    verify(res5).sendError(HttpServletResponse.SC_FORBIDDEN);

    // 6. Tunnel missing -> 503
    when(req.getQueryString()).thenReturn("workspace=%2Fworkspace");
    HttpServletResponse res6 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/safe?workspace=%2Fworkspace", req, res6);
    verify(res6).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

    // 7. Tunnel generation mismatch (view generation REPLACED) -> 409
    DaemonConnectionIdentity otherIdentity = new DaemonConnectionIdentity(ENV, "other-daemon");
    tunnels.register(otherIdentity);
    HttpServletResponse res7 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/safe", req, res7);
    verify(res7).sendError(HttpServletResponse.SC_CONFLICT);

    // 8. Bootstrap suffix prefix like /__ide/bootstrapxxx is NOT bootstrap endpoint
    HttpServletResponse res8 = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/__ide/bootstrapxxx", req, res8);
    // treated as data path -> 409 because otherTunnel does not match IDENTITY
    verify(res8).sendError(HttpServletResponse.SC_CONFLICT);
  }

  /** 受管绑定只认登记的 workspace 文件：folder/ew 与不匹配的 workspace 都不能覆盖绑定。 */
  @Test
  void dataPlaneRejectsFolderEmptyWorkspaceAndForeignWorkspaceOverrides() throws IOException {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/managed/zero.code-workspace"))));
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            new FakeEnvironmentIdeStreams(),
            authorizer,
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest folder = browserRequest();
    when(folder.getQueryString()).thenReturn("folder=%2Fmanaged%2Fzero.code-workspace");
    HttpServletResponse folderRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, "/index.html?folder=%2Fmanaged%2Fzero.code-workspace", folder, folderRes);
    verify(folderRes).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(folder, never()).getParameter(any());
    verify(folder, never()).getParameterValues(any());

    HttpServletRequest encodedFolder = browserRequest();
    when(encodedFolder.getQueryString()).thenReturn("%66older=%2Fetc");
    HttpServletResponse encodedFolderRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, "/index.html?%66older=%2Fetc", encodedFolder, encodedFolderRes);
    verify(encodedFolderRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest emptyWorkspace = browserRequest();
    when(emptyWorkspace.getQueryString()).thenReturn("ew=true");
    HttpServletResponse emptyRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/index.html?ew=true", emptyWorkspace, emptyRes);
    verify(emptyRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest foreign = browserRequest();
    when(foreign.getQueryString()).thenReturn("workspace=%2Fother.code-workspace");
    HttpServletResponse foreignRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, "/index.html?workspace=%2Fother.code-workspace", foreign, foreignRes);
    verify(foreignRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest duplicate = browserRequest();
    when(duplicate.getQueryString())
        .thenReturn("workspace=%2Fmanaged%2Fzero.code-workspace&workspace=%2Fother.code-workspace");
    HttpServletResponse duplicateRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV,
        VIEW,
        "/index.html?workspace=%2Fmanaged%2Fzero.code-workspace&workspace=%2Fother.code-workspace",
        duplicate,
        duplicateRes);
    verify(duplicateRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    HttpServletRequest malformed = browserRequest();
    when(malformed.getQueryString()).thenReturn("workspace=%ZZ");
    HttpServletResponse malformedRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, "/index.html?workspace=%ZZ", malformed, malformedRes);
    verify(malformedRes).sendError(HttpServletResponse.SC_FORBIDDEN);

    // 匹配登记事实的 workspace 文件仍被放行到数据面（本地隧道缺失时是 503，不是 403）。
    HttpServletRequest bound = browserRequest();
    when(bound.getQueryString()).thenReturn("workspace=%2Fmanaged%2Fzero.code-workspace");
    HttpServletResponse boundRes = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(
        ENV, VIEW, "/index.html?workspace=%2Fmanaged%2Fzero.code-workspace", bound, boundRes);
    verify(boundRes).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    verify(bound, never()).getParameter(any());
    verify(bound, never()).getParameterValues(any());
  }

  /**
   * 本地 HTTP 数据面在 Daemon 提前响应结束时必须等待并终止 pumpRequestBody 虚拟线程，保证退出 Filter 后不再读取 ServletInputStream。
   */
  @Test
  void localHttpAwaitsPumpTerminationBeforeReturningOnEarlyDaemonResponse() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);

    CompletableFuture<Void> readEntered = new CompletableFuture<>();
    AtomicInteger readsAfterReturn = new AtomicInteger();
    AtomicBoolean methodReturned = new AtomicBoolean();

    ServletInputStream blockingIn =
        new ServletInputStream() {
          private boolean firstChunkSent;

          @Override
          public boolean isFinished() {
            return false;
          }

          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setReadListener(ReadListener readListener) {}

          @Override
          public int read() {
            throw new UnsupportedOperationException();
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            if (methodReturned.get()) {
              readsAfterReturn.incrementAndGet();
            }
            if (!firstChunkSent) {
              firstChunkSent = true;
              b[off] = 'x';
              return 1;
            }
            readEntered.complete(null);
            try {
              Thread.sleep(5_000);
              return -1;
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new InterruptedIOException("pump interrupted on filter exit");
            }
          }
        };

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(req.getContentLengthLong()).thenReturn(1024L);
    when(req.getInputStream()).thenReturn(blockingIn);

    HttpServletResponse res = mock(HttpServletResponse.class);
    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              try {
                ByteBuffer first =
                    exchange
                        .fakeStream()
                        .peer()
                        .read()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                byte[] received = new byte[first.remaining()];
                first.get(received);
                assertEquals("x", new String(received, StandardCharsets.UTF_8));
                readEntered.get(5, TimeUnit.SECONDS);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
              // Daemon 在客户端请求体尚未发完时提前返回 204（例如限流或幂等命中）。
              exchange.respond(FakeIdeExchange.response(204, Map.of()));
            });

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/upload", req, res);
    methodReturned.set(true);
    awaitDaemonSide(daemonSide);

    verify(res).setStatus(204);
    assertEquals(0, readsAfterReturn.get());
  }

  /**
   * 表单 POST 的 workspace 校验只读原始 Query String，不调用 getParameter* 吞掉 application/x-www-form-urlencoded
   * 请求体。
   */
  @Test
  void formUrlEncodedPostPreservesRequestBodyWithoutTouchingServletParameters() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            browserAuthorizer(),
            mock(IdeBrowserSessionHandler.class),
            mock(IdeRemoteDataPlaneForwarder.class),
            sessionMonitor,
            streamAuthorization);

    byte[] formBytes = "folder=%2Fetc&key=value".getBytes(StandardCharsets.UTF_8);
    ByteArrayInputStream rawBody = new ByteArrayInputStream(formBytes);
    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getContextPath()).thenReturn("");
    when(req.getContentType()).thenReturn("application/x-www-form-urlencoded");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getQueryString()).thenReturn("workspace=%2Fworkspace");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(req.getContentLengthLong()).thenReturn((long) formBytes.length);
    when(req.getInputStream())
        .thenReturn(
            new ServletInputStream() {
              @Override
              public boolean isFinished() {
                return rawBody.available() == 0;
              }

              @Override
              public boolean isReady() {
                return true;
              }

              @Override
              public void setReadListener(ReadListener readListener) {}

              @Override
              public int read() {
                return rawBody.read();
              }
            });

    HttpServletResponse res = mock(HttpServletResponse.class);
    CompletableFuture<String> daemonReceivedBody = new CompletableFuture<>();
    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              try {
                ByteBuffer bodyChunk =
                    exchange
                        .fakeStream()
                        .peer()
                        .read()
                        .toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                byte[] bytes = new byte[bodyChunk.remaining()];
                bodyChunk.get(bytes);
                daemonReceivedBody.complete(new String(bytes, StandardCharsets.UTF_8));
              } catch (Exception e) {
                daemonReceivedBody.completeExceptionally(e);
                throw new RuntimeException(e);
              }
              exchange.respond(FakeIdeExchange.response(204, Map.of()));
            });

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/extension-post?workspace=%2Fworkspace", req, res);
    awaitDaemonSide(daemonSide);

    verify(req, never()).getParameter(any());
    verify(req, never()).getParameterValues(any());
    verify(req, never()).getParameterMap();
    verify(res).setStatus(204);
    assertEquals("folder=%2Fetc&key=value", daemonReceivedBody.get(5, TimeUnit.SECONDS));
  }

  @Test
  void localHttpHeadAndErrorScenarios() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    // 1. HEAD request returns without writing body
    HttpServletRequest headReq = browserRequest();
    when(headReq.getMethod()).thenReturn("HEAD");
    when(headReq.getContextPath()).thenReturn("");
    when(headReq.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(headReq.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse headRes = mock(HttpServletResponse.class);

    CompletableFuture<Void> headDaemonSide =
        startDaemonSide(
            tunnel, exchange -> exchange.respond(FakeIdeExchange.response(200, Map.of())));

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", headReq, headRes);
    awaitDaemonSide(headDaemonSide);
    verify(headRes).setStatus(200);

    // 2. Local WS dispatch failure waiting for headers returns 502
    HttpServletRequest wsReq = browserRequest();
    when(wsReq.getMethod()).thenReturn("GET");
    when(wsReq.getHeader("Connection")).thenReturn("Upgrade");
    when(wsReq.getHeader("Upgrade")).thenReturn("websocket");
    when(wsReq.getHeader("Sec-WebSocket-Version")).thenReturn("13");
    when(wsReq.getHeader("Sec-WebSocket-Key")).thenReturn("dGhlIHNhbXBsZSBub25jZQ==");
    when(wsReq.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(wsReq.getHeader("Origin")).thenReturn("http://localhost");
    when(wsReq.getScheme()).thenReturn("http");
    when(wsReq.getServerName()).thenReturn("localhost");
    when(wsReq.getServerPort()).thenReturn(80);
    when(wsReq.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse wsRes = mock(HttpServletResponse.class);

    CompletableFuture<Void> wsDaemonSide =
        startDaemonSide(
            tunnel, exchange -> exchange.failResponse(new IOException("tunnel closed")));

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/ws-fail", wsReq, wsRes);
    awaitDaemonSide(wsDaemonSide);
    verify(wsRes).sendError(HttpServletResponse.SC_BAD_GATEWAY);
  }

  @Test
  void localTunnelOpenHttpIllegalStateExceptionReturns503() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    EnvironmentIdeStream tunnel = mock(EnvironmentIdeStream.class);
    when(tunnel.identity()).thenReturn(IDENTITY);
    when(tunnel.open(any())).thenThrow(new IllegalStateException("tunnel draining"));

    EnvironmentIdeStreams tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", req, res);

    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void localTunnelOpenWebSocketIllegalStateExceptionReturns503() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    EnvironmentIdeStream tunnel = mock(EnvironmentIdeStream.class);
    when(tunnel.identity()).thenReturn(IDENTITY);
    when(tunnel.open(any())).thenThrow(new IllegalStateException("tunnel closed"));

    EnvironmentIdeStreams tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getHeader("Connection")).thenReturn("Upgrade");
    when(req.getHeader("Upgrade")).thenReturn("websocket");
    when(req.getHeader("Sec-WebSocket-Version")).thenReturn("13");
    when(req.getHeader("Sec-WebSocket-Key")).thenReturn("dGhlIHNhbXBsZSBub25jZQ==");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
    when(req.getScheme()).thenReturn("http");
    when(req.getServerName()).thenReturn("localhost");
    when(req.getServerPort()).thenReturn(80);
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/ws", req, res);

    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void localWebSocketHandoverFailureClosesExchangeAndReturns502() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    EnvironmentIdeStream.Exchange exchange = mock(EnvironmentIdeStream.Exchange.class);
    when(exchange.readResponse()).thenReturn(FakeIdeExchange.response(101, Map.of(), true));

    EnvironmentIdeStream tunnel = mock(EnvironmentIdeStream.class);
    when(tunnel.identity()).thenReturn(IDENTITY);
    when(tunnel.open(any())).thenReturn(exchange);

    EnvironmentIdeStreams tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getHeader("Connection")).thenReturn("Upgrade");
    when(req.getHeader("Upgrade")).thenReturn("websocket");
    when(req.getHeader("Sec-WebSocket-Version")).thenReturn("13");
    when(req.getHeader("Sec-WebSocket-Key")).thenReturn("dGhlIHNhbXBsZSBub25jZQ==");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
    when(req.getScheme()).thenReturn("http");
    when(req.getServerName()).thenReturn("localhost");
    when(req.getServerPort()).thenReturn(80);
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/ws", req, res);

    verify(res).sendError(HttpServletResponse.SC_BAD_GATEWAY);
    verify(exchange).close();
  }

  @Test
  void handleBrowserTrafficRouteEmptyReturns503() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.empty());

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", req, res);

    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void localHttpResponseHeadersFailureReturns502() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel, exchange -> exchange.failResponse(new IOException("headers error")));

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", req, res);
    awaitDaemonSide(daemonSide);

    verify(res).sendError(HttpServletResponse.SC_BAD_GATEWAY);
  }

  @Test
  void localHttpResponseStreamTransferFailureReturns502() throws Exception {
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = mock(IdeBrowserSessionHandler.class);
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            sessionHandler,
            forwarder,
            sessionMonitor,
            streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);
    when(res.getOutputStream())
        .thenReturn(
            new ServletOutputStream() {
              @Override
              public boolean isReady() {
                return true;
              }

              @Override
              public void setWriteListener(WriteListener writeListener) {}

              @Override
              public void write(int b) throws IOException {
                throw new IOException("simulated write failure");
              }

              @Override
              public void write(byte[] b, int off, int len) throws IOException {
                throw new IOException("simulated write failure");
              }
            });

    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              exchange.respond(FakeIdeExchange.response(200, Map.of()));
              exchange
                  .fakeStream()
                  .peer()
                  .write(ByteBuffer.wrap(new byte[] {1, 2, 3}))
                  .toCompletableFuture()
                  .join();
            });

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", req, res);
    awaitDaemonSide(daemonSide);

    verify(res).sendError(HttpServletResponse.SC_BAD_GATEWAY);
  }

  /**
   * 扮演 Daemon 侧：等到本次调用之后出现的新交换再执行动作，执行结果经返回的 future 交回测试线程。
   *
   * <p>后台失败不允许被吞掉，否则只会表现为等待超时。网关把响应体读到 EOF 后立即关闭交换，按隧道端口契约，尚未完成的半关闭观察会以 {@link
   * CancellationException} 结束，因此动作只等待自己真正依赖的效果：响应头已提交、写入已被网关读取。
   */
  private static HttpServletRequest browserRequest() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getHeaders("Origin"))
        .thenAnswer(
            ignored -> {
              String origin = request.getHeader("Origin");
              return origin == null
                  ? Collections.emptyEnumeration()
                  : Collections.enumeration(List.of(origin));
            });
    when(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE)).thenReturn(PRINCIPAL);
    when(request.getAttribute(IdeGatewayConstants.INTERNAL_USER_ID_ATTRIBUTE)).thenReturn(USER_ID);
    return request;
  }

  private static IdeDataViewAuthorizer browserAuthorizer() {
    IdeDataViewAuthorizer authorizer = mock(IdeDataViewAuthorizer.class);
    when(authorizer.belongsToUser(any(), any(), any(), any())).thenReturn(true);
    when(authorizer.authorize(any(), any(), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));
    return authorizer;
  }

  private static CompletableFuture<Void> startDaemonSide(
      FakeEnvironmentIdeStream tunnel, Consumer<FakeIdeExchange> action) {
    int known = tunnel.exchanges().size();
    CompletableFuture<Void> finished = new CompletableFuture<>();
    Thread.ofVirtual()
        .name("fake-daemon")
        .start(
            () -> {
              try {
                List<FakeIdeExchange> exchanges;
                while ((exchanges = tunnel.exchanges()).size() <= known) {
                  Thread.sleep(10);
                }
                action.accept(exchanges.get(known));
                finished.complete(null);
              } catch (Throwable error) {
                finished.completeExceptionally(error);
              }
            });
    return finished;
  }

  /** 等 Daemon 侧动作结束：失败以真实原因上报，超时说明动作依赖的效果始终没有出现。 */
  private static void awaitDaemonSide(CompletableFuture<Void> daemonSide) {
    try {
      daemonSide.get(5, TimeUnit.SECONDS);
    } catch (ExecutionException error) {
      throw new AssertionError("fake daemon side failed", error.getCause());
    } catch (TimeoutException error) {
      throw new AssertionError("fake daemon side did not finish in 5s", error);
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for the fake daemon side", error);
    }
  }
}
