package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.eclipse.jetty.util.Callback.NOOP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.ErrorCode;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.api.server.ServerSessionListener;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.GoAwayFrame;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.server.RawHTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.ArrayByteBufferPool;
import org.eclipse.jetty.io.ByteBufferPool;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.ScheduledExecutorScheduler;
import org.eclipse.jetty.util.thread.Scheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.Cancel;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonAdmission;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonHandshake;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSessions;
import fun.fengwk.kkstudio.platform.daemon.tunnel.EnvironmentTunnel;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelExchange;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelHttpRequest;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

class DaemonHttp2SessionLoopbackTest {

  private static final DaemonAdmission.Admitted ADMITTED =
      new DaemonAdmission.Admitted(
          EnvironmentId.parse("3f2a9c1e-7b4d-4e2a-9c6f-1a2b3c4d5e6f"), "inst-loopback");

  private ScheduledExecutorScheduler scheduler;
  private ExecutorService executor;
  private ByteBufferPool bufferPool;
  private Server server;
  private ServerConnector connector;

  @BeforeEach
  void setUp() throws Exception {
    scheduler = new ScheduledExecutorScheduler("loopback-scheduler-", false);
    scheduler.start();
    executor = Executors.newCachedThreadPool();
    bufferPool = new ArrayByteBufferPool();
    server = new Server();
    connector = new ServerConnector(server);
    server.addConnector(connector);
    server.start();
  }

  @AfterEach
  void tearDown() throws Exception {
    if (server != null) {
      server.stop();
    }
    executor.shutdownNow();
    if (scheduler != null) {
      scheduler.stop();
    }
  }

  @Test
  void fullSessionLifecycleHandshakeSendEnvelopeAndGoAwayDrainsTunnel() throws Exception {
    CompletableFuture<Session> serverSessionFuture = new CompletableFuture<>();

    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {
            serverSessionFuture.complete(session);
          }

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req
                && "/control".equals(req.getHttpURI().getPath())) {
              MetaData.Response response =
                  new MetaData.Response(
                      HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
              stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
              byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
              stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
              return new Stream.Listener() {};
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, scheduler);

    TestSessions.OpenResult openResult = fixture.sessions.openFuture.get(5, TimeUnit.SECONDS);
    assertNotNull(openResult);
    assertEquals(ADMITTED, openResult.admitted);

    // 发送 control envelope
    Envelope cancelEnv =
        Envelope.newBuilder()
            .setMessageType(MessageType.CANCEL)
            .setEnvironmentId(ADMITTED.environmentId().value().toString())
            .setInvocationId("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
            .setCancel(Cancel.getDefaultInstance())
            .build();
    assertEquals(DaemonOfferResult.ACCEPTED, openResult.control.offer(cancelEnv));

    // 服务端发送 GOAWAY，验证客户端隧道进入 drain 状态并拒绝新建流
    Session sSession = serverSessionFuture.get(5, TimeUnit.SECONDS);
    sSession.close(ErrorCode.NO_ERROR.code, "loopback-drain", NOOP);

    // 稍候片刻等待帧在内存管道中处理
    Thread.sleep(100);
    assertThrows(
        IllegalStateException.class,
        () ->
            fixture
                .clientSession
                .tunnel()
                .openHttp(new TunnelHttpRequest("GET", "/drain-test", Map.of())));

    fixture.clientSession.close();
    assertTrue(fixture.clientSession.isClosed());
  }

  /** 测试意图：客户端 drain 发出的 GOAWAY 必须是 NO_ERROR，且 last-stream-id 为 0（daemon 从不主动建流）。 */
  @Test
  void drainSendsGoAwayWithZeroLastStreamId() throws Exception {
    CompletableFuture<GoAwayFrame> receivedGoAway = new CompletableFuture<>();

    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public void onGoAway(Session session, GoAwayFrame frame) {
            receivedGoAway.complete(frame);
          }

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req
                && "/control".equals(req.getHttpURI().getPath())) {
              MetaData.Response response =
                  new MetaData.Response(
                      HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
              stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
              byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
              stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
              return new Stream.Listener() {};
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, scheduler);
    fixture.sessions.openFuture.get(5, TimeUnit.SECONDS);

    fixture.clientSession.drain();

    GoAwayFrame goAway = receivedGoAway.get(5, TimeUnit.SECONDS);
    assertEquals(0, goAway.getLastStreamId());
    assertEquals(ErrorCode.NO_ERROR.code, goAway.getError());
  }

  @Test
  void pingAckTimeoutFailsSession() throws Exception {
    ControlledScheduler controlledScheduler = new ControlledScheduler();

    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req
                && "/control".equals(req.getHttpURI().getPath())) {
              MetaData.Response response =
                  new MetaData.Response(
                      HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
              stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
              byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
              stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
              return new Stream.Listener() {};
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, controlledScheduler);

    // 等待握手完成并建立会话
    assertNotNull(fixture.sessions.openFuture.get(5, TimeUnit.SECONDS));

    // 断开 server → client 方向：Jetty 服务端会自动回 PING ACK，本测试要求 ACK 永不到达客户端，
    // 否则 ACK 可能在两次调度之间取消 30 秒超时任务，使断言随执行时序抖动。
    fixture.pair.serverPipe.link(null, fixture.pair.serverEndPoint);

    // 触发 15 秒 PING 定时任务，该任务发送 PING 帧并调度 30 秒 ACK 超时任务
    controlledScheduler.runScheduledTasks();

    // 触发 30 秒 ACK 超时任务（未收到 PING 响应）
    controlledScheduler.runScheduledTasks();

    // 验证连接因 PING 超时被关闭
    assertTrue(fixture.clientSession.isClosed());
  }

  @Test
  void webSocketCloseFailsAllStreamsWithIOException() throws Exception {
    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req) {
              if ("/control".equals(req.getHttpURI().getPath())) {
                MetaData.Response response =
                    new MetaData.Response(
                        HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
                stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
                byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
                stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
                return new Stream.Listener() {};
              } else if ("/long-poll".equals(req.getHttpURI().getPath())) {
                MetaData.Response response =
                    new MetaData.Response(
                        HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
                stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
                return new Stream.Listener() {};
              }
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, scheduler);

    fixture.sessions.openFuture.get(5, TimeUnit.SECONDS);

    // 打开一个流并读取
    TunnelExchange exchange =
        fixture
            .clientSession
            .tunnel()
            .openHttp(new TunnelHttpRequest("GET", "/long-poll", Map.of()));
    CompletableFuture<ByteBuffer> readFuture = exchange.stream().read().toCompletableFuture();

    // 模拟底层 WebSocket 发生异常中断
    fixture.pair.clientPipe.fail(new IOException("simulated network breakdown"));

    ExecutionException ex =
        assertThrows(ExecutionException.class, () -> readFuture.get(5, TimeUnit.SECONDS));
    assertTrue(ex.getCause() instanceof IOException);
    assertTrue(fixture.clientSession.isClosed());
  }

  @Test
  void controlStreamNon200StatusFailsSession() {
    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req
                && "/control".equals(req.getHttpURI().getPath())) {
              MetaData.Response response =
                  new MetaData.Response(
                      HttpStatus.INTERNAL_SERVER_ERROR_500,
                      "Internal Error",
                      HttpVersion.HTTP_2,
                      HttpFields.EMPTY);
              stream.headers(new HeadersFrame(stream.getId(), response, null, true), NOOP);
              return new Stream.Listener() {};
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, scheduler);

    awaitAbandoned(fixture.sessions);
    awaitClosed(fixture.clientSession);
    assertEquals(List.of(ADMITTED), fixture.sessions.abandoned);
  }

  @Test
  void sessionsOpenThrowsExceptionFailsSession() {
    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req
                && "/control".equals(req.getHttpURI().getPath())) {
              MetaData.Response response =
                  new MetaData.Response(
                      HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
              stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
              byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
              stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
              return new Stream.Listener() {};
            }
            return new Stream.Listener() {};
          }
        };

    TestSessions faultySessions =
        new TestSessions() {
          @Override
          public DaemonSession open(
              DaemonAdmission.Admitted admitted,
              DaemonControlChannel control,
              EnvironmentTunnel tunnel) {
            throw new IllegalStateException("simulated failure opening core session");
          }
        };

    LoopbackPair pair = new LoopbackPair(scheduler, executor);
    HttpConfiguration httpConfig = new HttpConfiguration();
    RawHTTP2ServerConnectionFactory h2Factory =
        new RawHTTP2ServerConnectionFactory(httpConfig, listener);

    Connection serverConn = h2Factory.newConnection(connector, pair.serverEndPoint);
    pair.serverEndPoint.setConnection(serverConn);
    pair.serverEndPoint.onOpen();
    serverConn.onOpen();

    DaemonHttp2ClientSession clientSession =
        new DaemonHttp2ClientSession(
            ADMITTED, pair.clientPipe, scheduler, executor, bufferPool, faultySessions);

    pair.clientPipe.attachEndPoint(clientSession.endPoint());
    pair.serverPipe.link(clientSession.endPoint(), pair.serverEndPoint);
    clientSession.start();

    // 建立结果失败时准入已释放、连接已关闭。
    awaitAbandoned(faultySessions);
    awaitClosed(clientSession);
    assertEquals(List.of(ADMITTED), faultySessions.abandoned);
  }

  /** 对端沉默且不回 RST 时，客户端主动关闭流必须立即释放本地交换与挂起 Future，且同会话后续交换正常继续。 */
  @Test
  void activeExchangeCloseWithSilentPeerReleasesImmediatelyAndAllowsSubsequentExchange()
      throws Exception {
    ServerSessionListener listener =
        new ServerSessionListener() {
          @Override
          public void onAccept(Session session) {}

          @Override
          public Stream.Listener onNewStream(Stream stream, HeadersFrame frame) {
            MetaData meta = frame.getMetaData();
            if (meta instanceof MetaData.Request req) {
              String path = req.getHttpURI().getPath();
              if ("/control".equals(path)) {
                MetaData.Response response =
                    new MetaData.Response(
                        HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
                stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
                byte[] ready = loadReadyFrame(ADMITTED.environmentId().value().toString());
                stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(ready), false), NOOP);
                return new Stream.Listener() {};
              } else if ("/silent-body".equals(path)) {
                // 回了 200 头但永远不发 body 也不回 RST。
                MetaData.Response response =
                    new MetaData.Response(
                        HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
                stream.headers(new HeadersFrame(stream.getId(), response, null, false), NOOP);
                return new Stream.Listener() {};
              } else if ("/silent-headers".equals(path)) {
                // 对端完全沉默，连响应头也不回。
                return new Stream.Listener() {};
              } else if ("/echo".equals(path)) {
                MetaData.Response response =
                    new MetaData.Response(
                        HttpStatus.OK_200, "OK", HttpVersion.HTTP_2, HttpFields.EMPTY);
                stream.headers(
                    new HeadersFrame(stream.getId(), response, null, false),
                    Callback.from(
                        () ->
                            stream.data(
                                new DataFrame(
                                    stream.getId(),
                                    ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8)),
                                    true),
                                NOOP),
                        err -> {}));
                return new Stream.Listener() {};
              }
            }
            return new Stream.Listener() {};
          }
        };

    LoopbackFixture fixture = startFixture(listener, scheduler);
    fixture.sessions.openFuture.get(5, TimeUnit.SECONDS);

    DaemonEnvironmentTunnel tunnel = fixture.clientSession.tunnel();
    TunnelExchange silentBody =
        tunnel.openHttp(new TunnelHttpRequest("GET", "/silent-body", Map.of()));
    assertEquals(
        200, silentBody.responseHeaders().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
    CompletableFuture<ByteBuffer> pendingRead = silentBody.stream().read().toCompletableFuture();

    TunnelExchange silentHeaders =
        tunnel.openHttp(new TunnelHttpRequest("GET", "/silent-headers", Map.of()));
    CompletableFuture<TunnelExchange.Response> pendingHeaders =
        silentHeaders.responseHeaders().toCompletableFuture();

    assertEquals(2, tunnel.activeExchangeCount());

    silentBody.close();
    silentHeaders.close();

    // 不依赖对端回 RST：本地活跃计数归零，等待方立即收到 CancellationException。
    assertEquals(0, tunnel.activeExchangeCount());
    assertThrows(CancellationException.class, () -> pendingRead.get(1, TimeUnit.SECONDS));
    assertThrows(CancellationException.class, () -> pendingHeaders.get(1, TimeUnit.SECONDS));

    // 同一 HTTP/2 会话的后续交换照常完成。
    TunnelExchange echo = tunnel.openHttp(new TunnelHttpRequest("GET", "/echo", Map.of()));
    assertEquals(
        200, echo.responseHeaders().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
    ByteBuffer body = echo.stream().read().toCompletableFuture().get(5, TimeUnit.SECONDS);
    assertNotNull(body);
    assertEquals("ok", StandardCharsets.UTF_8.decode(body).toString());
    echo.close();
    assertEquals(0, tunnel.activeExchangeCount());

    fixture.clientSession.close();
    assertTrue(fixture.clientSession.isClosed());
  }

  /** 握手完成与失败都是异步发生的：这里用有界轮询观察公开的连接状态。 */
  private static void awaitClosed(DaemonHttp2ClientSession clientSession) {
    awaitCondition(clientSession::isClosed, "client session must be closed within 5s");
  }

  /** 准入释放发生在连接关闭标记之后，因此必须单独等它落地。 */
  private static void awaitAbandoned(TestSessions sessions) {
    awaitCondition(() -> !sessions.abandoned.isEmpty(), "admission must be released within 5s");
  }

  private static void awaitCondition(BooleanSupplier condition, String message) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        fail(message);
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        fail("interrupted while waiting: " + message, error);
      }
    }
  }

  private LoopbackFixture startFixture(
      ServerSessionListener serverListener, Scheduler fixtureScheduler) {
    TestSessions sessions = new TestSessions();
    LoopbackPair pair = new LoopbackPair(fixtureScheduler, executor);

    HttpConfiguration httpConfig = new HttpConfiguration();
    RawHTTP2ServerConnectionFactory h2Factory =
        new RawHTTP2ServerConnectionFactory(httpConfig, serverListener);

    Connection serverConn = h2Factory.newConnection(connector, pair.serverEndPoint);
    pair.serverEndPoint.setConnection(serverConn);
    pair.serverEndPoint.onOpen();
    serverConn.onOpen();

    DaemonHttp2ClientSession clientSession =
        new DaemonHttp2ClientSession(
            ADMITTED, pair.clientPipe, fixtureScheduler, executor, bufferPool, sessions);

    pair.clientPipe.attachEndPoint(clientSession.endPoint());
    pair.serverPipe.link(clientSession.endPoint(), pair.serverEndPoint);
    clientSession.start();

    return new LoopbackFixture(pair, clientSession, sessions, serverConn);
  }

  private static byte[] loadReadyFrame(String environmentId) {
    Path p = Path.of("src/main/protocol/golden/ready.bin");
    try {
      Envelope golden = ControlProtocolCodec.decodeBinary(Files.readAllBytes(p));
      Envelope ready = golden.toBuilder().setEnvironmentId(environmentId).build();
      return ControlProtocolCodec.encodeFrame(ready);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  private record LoopbackFixture(
      LoopbackPair pair,
      DaemonHttp2ClientSession clientSession,
      TestSessions sessions,
      Connection serverConn) {}

  private static final class LoopbackPair {
    final DaemonLoopbackPipe clientPipe;
    final DaemonLoopbackPipe serverPipe;
    final WebSocketEndPoint serverEndPoint;

    LoopbackPair(Scheduler scheduler, ExecutorService executor) {
      this.clientPipe = new DaemonLoopbackPipe(executor);
      this.serverPipe = new DaemonLoopbackPipe(executor);
      this.serverEndPoint = new WebSocketEndPoint(scheduler, serverPipe);
      this.clientPipe.link(serverEndPoint, null);
      this.serverPipe.link(null, serverEndPoint);
    }
  }

  private static final class ControlledScheduler extends ScheduledExecutorScheduler {
    private final List<Runnable> tasks = new ArrayList<>();

    @Override
    public Task schedule(Runnable task, long delay, TimeUnit unit) {
      synchronized (tasks) {
        tasks.add(task);
      }
      return () -> {
        synchronized (tasks) {
          return tasks.remove(task);
        }
      };
    }

    void runScheduledTasks() {
      List<Runnable> copy;
      synchronized (tasks) {
        copy = new ArrayList<>(tasks);
        tasks.clear();
      }
      for (Runnable r : copy) {
        r.run();
      }
    }
  }

  private static class TestSessions implements DaemonSessions {
    final CompletableFuture<OpenResult> openFuture = new CompletableFuture<>();
    final List<DaemonAdmission.Admitted> abandoned = new CopyOnWriteArrayList<>();

    record OpenResult(
        DaemonAdmission.Admitted admitted,
        DaemonControlChannel control,
        EnvironmentTunnel tunnel) {}

    @Override
    public boolean authenticate(DaemonHandshake handshake) {
      return true;
    }

    @Override
    public DaemonAdmission admit(DaemonHandshake handshake) {
      return ADMITTED;
    }

    @Override
    public void abandon(DaemonAdmission.Admitted admitted) {
      abandoned.add(admitted);
    }

    @Override
    public DaemonSession open(
        DaemonAdmission.Admitted admitted, DaemonControlChannel control, EnvironmentTunnel tunnel) {
      openFuture.complete(new OpenResult(admitted, control, tunnel));
      return new DaemonSession() {
        @Override
        public void receive(Envelope envelope) {}

        @Override
        public void close() {}

        @Override
        public void closed() {}
      };
    }
  }
}
