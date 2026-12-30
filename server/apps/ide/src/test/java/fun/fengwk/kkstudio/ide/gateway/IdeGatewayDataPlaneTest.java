package fun.fengwk.kkstudio.ide.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.daemon.IdeCommandTransport;
import fun.fengwk.kkstudio.ide.view.IdeBootstrapTicketService;
import fun.fengwk.kkstudio.ide.view.IdeBrowserSessionBinding;
import fun.fengwk.kkstudio.ide.view.IdeGatewayConstants;
import fun.fengwk.kkstudio.ide.view.IdeViewSnapshotStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.StudioSessionDigest;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.daemon.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeEnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeEnvironmentIdeStreams;
import fun.fengwk.kkstudio.platform.daemon.ide.testing.FakeIdeExchange;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

class IdeGatewayDataPlaneTest {

  private static final EnvironmentId ENV = EnvironmentId.parse("9007199254740993");
  private static final UUID VIEW = UUID.fromString("22222222-2222-4222-8222-222222222222");
  private static final Long USER_ID = 9007199254740993L;
  private static final StudioPrincipal PRINCIPAL = new StudioPrincipal(USER_ID, StudioRole.USER);
  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(ENV, "daemon-1");

  private final IdeGatewayOrigins origins = new IdeGatewayOrigins("http://localhost");
  private final IdeStreamAuthorization streamAuthorization = mock(IdeStreamAuthorization.class);

  @BeforeEach
  void returnUnwrappedExchangeFromStreamAuthorization() {
    when(streamAuthorization.protect(any(), any(), any()))
        .thenAnswer(invocation -> invocation.getArgument(1));
  }

  @Test
  void onlyWorkbenchDocumentGetReceivesTrustedMetadata() throws IOException {
    var config = mock(IdeGatewayOrigins.class);
    when(config.configuredOrigin()).thenReturn("http://localhost");
    when(config.staticBase()).thenReturn("/ide-static/4.149.0-test");
    var handler = provenSessionHandler();
    when(handler.provenSession(any(), any(), any()))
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
    var tunnels = mock(EnvironmentIdeStreams.class);
    var tunnel = mock(EnvironmentIdeStream.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));
    when(tunnel.identity()).thenReturn(IDENTITY);
    when(tunnel.open(any())).thenThrow(new IllegalStateException("end test at OPEN"));
    var gateway =
        new IdeGatewayDataPlane(
            localRegistry(),
            tunnels,
            browserAuthorizer(),
            handler,
            mock(IdeRemoteDataPlaneForwarder.class),
            config,
            streamAuthorization);
    var request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getHeaderNames())
        .thenAnswer(ignored -> Collections.enumeration(List.of("X-KK-Studio-Origin")));
    when(request.getHeaders("X-KK-Studio-Origin"))
        .thenAnswer(ignored -> Collections.enumeration(List.of("https://spoofed.example")));
    gateway.handleBrowserTraffic(
        ENV, VIEW, "/?workspace=%2Fworkspace", request, mock(HttpServletResponse.class));
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    gateway.handleBrowserTraffic(
        ENV, VIEW, "/resource.js", request, mock(HttpServletResponse.class));
    var opened = ArgumentCaptor.forClass(IdeStreamOpen.class);
    verify(tunnel, times(2)).open(opened.capture());
    var document = opened.getAllValues().getFirst();
    assertEquals("http://localhost:8080", document.getStudioOrigin());
    assertEquals("/ide-static/4.149.0-test", document.getStaticBase());
    assertEquals(0, document.getHeadersCount());
    var resource = opened.getAllValues().getLast();
    assertFalse(resource.hasStudioOrigin());
    assertFalse(resource.hasStaticBase());
    assertEquals(0, resource.getHeadersCount());
  }

  @Test
  void rejectsCrossSiteOrUnsafePath() throws IOException {
    EnvironmentOwnerRoutes registry = localRegistry();
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
  void accountMembershipIsNotRecheckedAfterAProvenBrowserSession() throws IOException {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            new FakeEnvironmentIdeStreams(),
            authorizer,
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
            streamAuthorization);
    HttpServletRequest request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(request.getHeader("Cookie")).thenReturn("kk_ide_session=bound-to-another-user");
    HttpServletResponse response = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/index.html", request, response);

    verify(response).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

    HttpServletResponse ownerResponse = mock(HttpServletResponse.class);
    dataPlane.handleInternalDataPlane(ENV, VIEW, "/index.html", browserRequest(), ownerResponse);
    verify(ownerResponse).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @Test
  void routesToRemoteWhenNotLocal() throws IOException {
    EnvironmentOwnerRoutes registry = localRegistry();
    ClusterOwnerRoute remoteRoute = ClusterOwnerRoute.remote(UUID.randomUUID());
    when(registry.route(ENV)).thenReturn(Optional.of(remoteRoute));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = mock(IdeDataViewAuthorizer.class);
    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
    EnvironmentOwnerRoutes registry = localRegistry();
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

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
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

  /** 后台复核只用请求线程取得的证明快照：响应结束后不访问已回收的请求，撤销与过期仍会断开连接。 */
  @Test
  void backgroundReviewNeverReadsTheRequestAndStillRevokes() throws Exception {
    var accounts = mock(StudioAccountService.class);
    when(accounts.authenticateByDigest(any())).thenReturn(Optional.of(PRINCIPAL));
    var clock = new MutableClock();
    var sessions =
        new IdeBrowserSessionRegistry(new SecureRandom(), clock, Duration.ofHours(1), accounts);
    var digest = new StudioSessionDigest("a".repeat(64));
    var handler =
        new IdeBrowserSessionHandler(
            mock(IdeBootstrapTicketService.class),
            sessions,
            mock(IdeViewSnapshotStore.class),
            mock(IdeCommandTransport.class),
            mock(IdeBrowserUseAccess.class),
            mock(SpaceAccess.class));
    var tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);
    var captured = new AtomicReference<BooleanSupplier>();
    var capture = mock(IdeStreamAuthorization.class);
    when(capture.protect(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              captured.set(invocation.getArgument(2));
              return invocation.getArgument(1);
            });
    var dataPlane =
        new IdeGatewayDataPlane(
            localRegistry(),
            tunnels,
            browserAuthorizer(),
            handler,
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
            capture);

    Supplier<String> login =
        () ->
            sessions.open(
                new IdeBrowserSessionBinding(
                    IDENTITY,
                    VIEW.toString(),
                    1L,
                    "/workspace",
                    USER_ID,
                    null,
                    digest,
                    "http://localhost:8080",
                    "http://localhost"));
    String token = login.get();
    var recycled = new AtomicBoolean();
    var readsAfterRecycle = new AtomicInteger();
    HttpServletRequest live = browserRequest();
    when(live.getMethod()).thenReturn("GET");
    when(live.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(live.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(live.getCookies())
        .thenReturn(new Cookie[] {new Cookie(IdeGatewayConstants.SESSION_COOKIE_NAME, token)});
    var request =
        (HttpServletRequest)
            Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class},
                (proxy, method, args) -> {
                  if (recycled.get()) {
                    readsAfterRecycle.incrementAndGet();
                    throw new IllegalStateException("request has been recycled");
                  }
                  return method.invoke(live, args);
                });
    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              exchange.respond(FakeIdeExchange.response(204, Map.of()));
              exchange.fakeStream().peer().endOutput();
            });

    dataPlane.handleBrowserTraffic(
        ENV, VIEW, "/resource.js", request, mock(HttpServletResponse.class));
    awaitDaemonSide(daemonSide);
    recycled.set(true);

    BooleanSupplier review = captured.get();
    assertTrue(review.getAsBoolean());

    var ticks = new AtomicLong();
    var authorization = new IdeStreamAuthorization(mock(NotificationBus.class), ticks::get);
    try {
      var verdicts = new LinkedBlockingQueue<Boolean>();
      var delegate = mock(EnvironmentIdeStream.Exchange.class);
      authorization.protect(
          ENV,
          delegate,
          () -> {
            boolean verdict = review.getAsBoolean();
            verdicts.add(verdict);
            return verdict;
          });
      assertEquals(Boolean.TRUE, verdicts.poll(5, TimeUnit.SECONDS));

      when(accounts.authenticateByDigest(any())).thenReturn(Optional.empty());
      ticks.addAndGet(Duration.ofSeconds(5).toNanos());
      Boolean verdict = null;
      for (int attempt = 0; verdict == null && attempt < 500; attempt++) {
        authorization.tick();
        verdict = verdicts.poll(10, TimeUnit.MILLISECONDS);
      }
      assertEquals(Boolean.FALSE, verdict);
      verify(delegate, timeout(5_000)).close();
    } finally {
      authorization.stop();
    }

    when(accounts.authenticateByDigest(any())).thenReturn(Optional.of(PRINCIPAL));
    assertTrue(review.getAsBoolean());
    clock.advance(Duration.ofHours(1));
    assertFalse(review.getAsBoolean(), "expired view session");
    assertEquals(0, readsAfterRecycle.get());
  }

  private static final class MutableClock extends Clock {
    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    private void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }
  }

  @Test
  void localHttpWritesFirstChunkBeforeReadingRest() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());

    AtomicInteger bytesReceived = new AtomicInteger();
    HttpServletResponse res = mock(HttpServletResponse.class);
    int chunkSize = 16 * 1024;
    var firstWritten = new CompletableFuture<Void>();
    ServletOutputStream browserOut =
        new ServletOutputStream() {
          @Override
          public boolean isReady() {
            return true;
          }

          @Override
          public void setWriteListener(WriteListener writeListener) {}

          @Override
          public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
          }

          @Override
          public void write(byte[] b, int off, int len) {
            if (bytesReceived.addAndGet(len) >= chunkSize) {
              firstWritten.complete(null);
            }
          }
        };
    when(res.getOutputStream()).thenReturn(browserOut);

    int totalChunks = 50;
    CompletableFuture<Void> daemonSide =
        startDaemonSide(
            tunnel,
            exchange -> {
              exchange.respond(
                  FakeIdeExchange.response(
                      200, Map.of("Content-Type", List.of("application/octet-stream"))));
              byte[] chunk = new byte[chunkSize];
              try {
                for (int i = 0; i < totalChunks; i++) {
                  exchange
                      .fakeStream()
                      .peer()
                      .write(ByteBuffer.wrap(chunk))
                      .toCompletableFuture()
                      .join();
                  if (i == 0) {
                    firstWritten.orTimeout(5, TimeUnit.SECONDS).join();
                  }
                }
              } finally {
                exchange.fakeStream().peer().endOutput();
              }
            });

    String rawPathAndQuery = "/large-file.bin?workspace=%2Fworkspace";
    dataPlane.handleBrowserTraffic(ENV, VIEW, rawPathAndQuery, req, res);
    awaitDaemonSide(daemonSide);

    assertEquals(rawPathAndQuery, tunnel.exchanges().getFirst().request().getPathAndQuery());
    assertEquals(totalChunks * chunkSize, bytesReceived.get());
  }

  @Test
  void websocketUpgradeIsRejectedBeforeDispatch() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            browserAuthorizer(),
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
            streamAuthorization);

    HttpServletRequest request = browserRequest();
    when(request.getMethod()).thenReturn("GET");
    when(request.getHeader("Connection")).thenReturn("Upgrade");
    when(request.getHeader("Upgrade")).thenReturn("websocket");
    when(request.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    HttpServletResponse response = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/ws", request, response);

    verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(registry, never()).route(any());
  }

  @Test
  void localHttpApplicationRejectionPreservesStatusAndHeaders() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    FakeEnvironmentIdeStreams streams = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream stream = streams.register(IDENTITY);
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            streams,
            browserAuthorizer(),
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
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
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    FakeEnvironmentIdeStreams streams = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream stream = streams.register(IDENTITY);
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            streams,
            browserAuthorizer(),
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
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
    EnvironmentOwnerRoutes registry = localRegistry();
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

    HttpServletRequest req = browserRequest();
    HttpServletResponse res = mock(HttpServletResponse.class);

    // 1. Bootstrap: No route -> 503
    when(registry.route(ENV)).thenReturn(Optional.empty());
    dataPlane.handleBrowserTraffic(
        ENV, VIEW, IdeGatewayConstants.BOOTSTRAP_ENDPOINT + "?token=123", req, res);
    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);

    // 2. Bootstrap: Remote route -> forwardManagementHttp
    ClusterOwnerRoute remote = ClusterOwnerRoute.remote(UUID.randomUUID());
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
    EnvironmentOwnerRoutes registry = localRegistry();
    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
    EnvironmentOwnerRoutes registry = localRegistry();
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
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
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
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            authorizer,
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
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
    when(req.getHeader("Origin")).thenReturn("http://localhost");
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
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void formUrlEncodedPostPreservesRequestBodyWithoutTouchingServletParameters(boolean fixedLength)
      throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry,
            tunnels,
            browserAuthorizer(),
            provenSessionHandler(),
            mock(IdeRemoteDataPlaneForwarder.class),
            origins,
            streamAuthorization);

    byte[] formBytes = "folder=%2Fetc&key=value".getBytes(StandardCharsets.UTF_8);
    ByteArrayInputStream rawBody = new ByteArrayInputStream(formBytes);
    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
    when(req.getContextPath()).thenReturn("");
    when(req.getContentType()).thenReturn("application/x-www-form-urlencoded");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeader("Cookie")).thenReturn("kk_ide_session=token");
    when(req.getQueryString()).thenReturn("workspace=%2Fworkspace");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(req.getContentLengthLong()).thenReturn(fixedLength ? (long) formBytes.length : -1L);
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
    IdeStreamOpen open = tunnel.exchanges().getFirst().request();
    assertEquals(fixedLength, open.hasContentLength());
    if (fixedLength) {
      assertEquals(formBytes.length, open.getContentLength());
    }
  }

  private IdeGatewayDataPlane localPlane(EnvironmentIdeStream tunnel, IdeGatewayOrigins config) {
    var tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));
    when(tunnel.identity()).thenReturn(IDENTITY);
    return new IdeGatewayDataPlane(
        localRegistry(),
        tunnels,
        browserAuthorizer(),
        provenSessionHandler(),
        mock(IdeRemoteDataPlaneForwarder.class),
        config,
        streamAuthorization);
  }

  @Test
  void invalidStaticVersionPreventsDocumentOpen(@TempDir Path dir) throws Exception {
    Files.writeString(
        dir.resolve("kk-studio-managed-runtime.json"), "{\"codeServerVersion\":\"bad/version\"}");
    var previous = Thread.currentThread().getContextClassLoader();
    IdeGatewayOrigins config;
    try (var loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, previous)) {
      Thread.currentThread().setContextClassLoader(loader);
      config = new IdeGatewayOrigins("http://localhost");
    } finally {
      Thread.currentThread().setContextClassLoader(previous);
    }
    var tunnel = mock(EnvironmentIdeStream.class);
    var plane = localPlane(tunnel, config);
    var req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    var res = mock(HttpServletResponse.class);
    plane.handleBrowserTraffic(ENV, VIEW, "/?workspace=%2Fworkspace", req, res);
    verify(res).sendError(503);
    verify(tunnel, never()).open(any());
  }

  @Test
  void localHttpHeadRequestReturnsWithoutBody() throws Exception {
    var tunnel = mock(EnvironmentIdeStream.class);
    var dataPlane = localPlane(tunnel, origins);
    HttpServletRequest headReq = browserRequest();
    when(headReq.getMethod()).thenReturn("HEAD");
    when(headReq.getContextPath()).thenReturn("");
    when(headReq.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(headReq.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse headRes = mock(HttpServletResponse.class);

    var exchange = mock(EnvironmentIdeStream.Exchange.class);
    when(tunnel.open(any())).thenReturn(exchange);
    when(exchange.readResponse()).thenReturn(FakeIdeExchange.response(200, Map.of()));
    when(exchange.read())
        .thenReturn(CompletableFuture.completedFuture(ByteBuffer.wrap(new byte[] {1})))
        .thenReturn(CompletableFuture.completedFuture(null));
    when(exchange.endOutput()).thenReturn(CompletableFuture.completedFuture(null));

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", headReq, headRes);
    verify(headRes).setStatus(200);
    verify(exchange, never()).read();
    verify(exchange).close();
    verify(headRes, never()).getOutputStream();
    verify(headRes, never()).sendError(any(Integer.class));
  }

  @Test
  void localTunnelOpenHttpIllegalStateExceptionReturns503() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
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

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
  void websocketUpgradeDoesNotOpenDrainingTunnel() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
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

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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

    verify(res).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(tunnel, never()).open(any());
  }

  @Test
  void websocketUpgradeDoesNotOpenTunnelForHandover() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    EnvironmentIdeStream tunnel = mock(EnvironmentIdeStream.class);
    when(tunnel.identity()).thenReturn(IDENTITY);

    EnvironmentIdeStreams tunnels = mock(EnvironmentIdeStreams.class);
    when(tunnels.local(ENV)).thenReturn(Optional.of(tunnel));

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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

    verify(res).sendError(HttpServletResponse.SC_FORBIDDEN);
    verify(tunnel, never()).open(any());
  }

  @Test
  void handleBrowserTrafficRouteEmptyReturns503() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.empty());

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

    HttpServletRequest req = browserRequest();
    when(req.getMethod()).thenReturn("GET");
    when(req.getContextPath()).thenReturn("");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    HttpServletResponse res = mock(HttpServletResponse.class);

    dataPlane.handleBrowserTraffic(ENV, VIEW, "/file.txt", req, res);

    verify(res).sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void interruptedHeaderWaitClosesExchangeAndStopsPump(boolean mux) throws Exception {
    var tunnel = mock(EnvironmentIdeStream.class);
    var plane = localPlane(tunnel, origins);
    var req = browserRequest();
    when(req.getMethod()).thenReturn("POST");
    when(req.getHeader("Origin")).thenReturn("http://localhost");
    when(req.getHeader("Sec-Fetch-Site")).thenReturn("same-origin");
    when(req.getHeaderNames()).thenReturn(Collections.emptyEnumeration());
    when(req.getContentLengthLong()).thenReturn(1L);
    var input = mock(ServletInputStream.class);
    when(req.getInputStream()).thenReturn(input);
    var pump = new CompletableFuture<Thread>();
    var release = new CompletableFuture<Void>();
    when(input.read(any(byte[].class)))
        .thenAnswer(
            call -> {
              pump.complete(Thread.currentThread());
              try {
                release.get(5, TimeUnit.SECONDS);
              } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
              }
              return -1;
            });
    var exchange = mock(EnvironmentIdeStream.Exchange.class);
    when(tunnel.open(any())).thenReturn(exchange);
    var reading = new CompletableFuture<Thread>();
    var closed = new CompletableFuture<Void>();
    when(exchange.readResponse())
        .thenAnswer(
            call -> {
              reading.complete(Thread.currentThread());
              closed.get(5, TimeUnit.SECONDS);
              throw new IOException("closed");
            });
    doAnswer(
            call -> {
              closed.complete(null);
              return null;
            })
        .when(exchange)
        .close();
    var frame = new ByteArrayOutputStream();
    var writingPayload = new CountDownLatch(1);
    var lengthSent = new CountDownLatch(1);
    var output =
        new FilterOutputStream(frame) {
          @Override
          public void write(byte[] bytes, int offset, int length) throws IOException {
            // MuxSession.write 在上一块（帧长）仍待发送时可中断地等待。
            if (frame.size() == Integer.BYTES) {
              writingPayload.countDown();
              try {
                assertTrue(lengthSent.await(5, TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while sending Mux response");
              }
            }
            out.write(bytes, offset, length);
          }
        };
    HttpServletResponse res =
        mux
            ? new IdeMuxHttpServletResponse(new DataOutputStream(output))
            : mock(HttpServletResponse.class);
    var result =
        new FutureTask<Boolean>(
            () -> {
              if (mux) {
                plane.handleInternalDataPlane(ENV, VIEW, "/upload", req, res);
              } else {
                plane.handleBrowserTraffic(ENV, VIEW, "/upload", req, res);
              }
              assertFalse(pump.getNow(Thread.currentThread()).isAlive());
              return Thread.currentThread().isInterrupted();
            });
    Thread caller = Thread.startVirtualThread(result);
    try {
      pump.get(5, TimeUnit.SECONDS);
      Thread reader = reading.get(5, TimeUnit.SECONDS);
      caller.interrupt();
      if (mux) {
        assertTrue(writingPayload.await(5, TimeUnit.SECONDS));
        lengthSent.countDown();
      }
      boolean interrupted = result.get(5, TimeUnit.SECONDS);
      if (mux) {
        var wire = new DataInputStream(new ByteArrayInputStream(frame.toByteArray()));
        assertEquals(502, IdeMuxHttpProtocol.readResponse(wire).status());
        assertEquals(-1, wire.read());
      } else {
        verify(res).sendError(502);
      }
      verify(exchange).close();
      verify(input).close();
      assertTrue(reader.join(Duration.ofSeconds(5)));
      assertTrue(interrupted);
    } finally {
      lengthSent.countDown();
      release.complete(null);
      closed.complete(null);
      caller.interrupt();
      caller.join(5000);
    }
  }

  @Test
  void localHttpResponseHeadersFailureReturns502() throws Exception {
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
    EnvironmentOwnerRoutes registry = localRegistry();
    when(registry.route(ENV)).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));

    FakeEnvironmentIdeStreams tunnels = new FakeEnvironmentIdeStreams();
    FakeEnvironmentIdeStream tunnel = tunnels.register(IDENTITY);

    IdeDataViewAuthorizer authorizer = browserAuthorizer();
    when(authorizer.authorize(eq(ENV), eq(VIEW), any()))
        .thenReturn(
            Optional.of(
                new IdeDataViewAuthorizer.IdeDataViewAccess(
                    IDENTITY, VIEW, 1L, Set.of("/workspace"))));

    IdeBrowserSessionHandler sessionHandler = provenSessionHandler();
    IdeRemoteDataPlaneForwarder forwarder = mock(IdeRemoteDataPlaneForwarder.class);

    IdeGatewayDataPlane dataPlane =
        new IdeGatewayDataPlane(
            registry, tunnels, authorizer, sessionHandler, forwarder, origins, streamAuthorization);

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
    when(request.getScheme()).thenReturn("http");
    when(request.getServerName()).thenReturn("localhost");
    when(request.getServerPort()).thenReturn(80);
    when(request.getHeaders("Origin"))
        .thenAnswer(
            ignored -> {
              String origin = request.getHeader("Origin");
              return origin == null
                  ? Collections.emptyEnumeration()
                  : Collections.enumeration(List.of(origin));
            });
    when(request.getAttribute(StudioBrowserSession.PRINCIPAL_ATTRIBUTE)).thenReturn(PRINCIPAL);
    return request;
  }

  private static EnvironmentOwnerRoutes localRegistry() {
    EnvironmentOwnerRoutes registry = mock(EnvironmentOwnerRoutes.class);
    when(registry.route(any())).thenReturn(Optional.of(ClusterOwnerRoute.local(UUID.randomUUID())));
    return registry;
  }

  private static IdeBrowserSessionHandler provenSessionHandler() {
    IdeBrowserSessionHandler handler = mock(IdeBrowserSessionHandler.class);
    when(handler.provenSession(any(), any(), any()))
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
    return handler;
  }

  private static IdeDataViewAuthorizer browserAuthorizer() {
    IdeDataViewAuthorizer authorizer = mock(IdeDataViewAuthorizer.class);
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
