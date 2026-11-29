package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.ErrorCode;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.frames.PingFrame;
import org.eclipse.jetty.http2.frames.PriorityFrame;
import org.eclipse.jetty.http2.frames.PushPromiseFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.http2.frames.SettingsFrame;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Promise;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelExchange;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelHttpRequest;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelStream;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class DaemonEnvironmentTunnelTest {

  private static final DaemonConnectionIdentity IDENTITY =
      new DaemonConnectionIdentity(
          EnvironmentId.parse("3f2a9c1e-7b4d-4e2a-9c6f-1a2b3c4d5e6f"), "inst-1");

  private TestSession session;
  private DaemonEnvironmentTunnel tunnel;

  @BeforeEach
  void setUp() {
    session = new TestSession();
    tunnel = new DaemonEnvironmentTunnel(IDENTITY, session, () -> false);
  }

  @Test
  void openHttpStreamsRequestAndResponseAndSkipsInformational1xx() throws Exception {
    TunnelHttpRequest request =
        new TunnelHttpRequest("POST", "/test", Map.of("x-custom", List.of("v1")));
    TunnelExchange exchange = tunnel.openHttp(request);

    assertEquals(1, session.streamsCreated.size());
    TestStream stream = session.streamsCreated.get(0);
    assertNotNull(stream);

    // 1. 发送 100 Continue 信息响应，不应该使 responseHeaders 完成
    MetaData.Response info100 =
        new MetaData.Response(100, "Continue", HttpVersion.HTTP_2, HttpFields.build());
    stream.listener.onHeaders(stream, new HeadersFrame(info100, null, false));
    assertFalse(exchange.responseHeaders().toCompletableFuture().isDone());

    // 2. 发送最终 200 响应
    HttpFields.Mutable respFields = HttpFields.build();
    respFields.add("content-type", "application/json");
    MetaData.Response respMeta = new MetaData.Response(200, "OK", HttpVersion.HTTP_2, respFields);
    stream.listener.onHeaders(stream, new HeadersFrame(respMeta, null, false));

    TunnelExchange.Response response = exchange.responseHeaders().toCompletableFuture().get();
    assertEquals(200, response.status());
    assertEquals(List.of("application/json"), response.headers().get("content-type"));

    // 写请求体并推进 position
    TunnelStream tunnelStream = exchange.stream();
    ByteBuffer writeBuf = ByteBuffer.wrap(new byte[] {1, 2, 3});
    CompletableFuture<Void> writeStage = tunnelStream.write(writeBuf).toCompletableFuture();
    assertEquals(3, writeBuf.position()); // 成功时 position 推进到 limit
    stream.completeLatestData();
    writeStage.get();

    // 3. 验证未 read 时不 demand（严格反压，杜绝无界预读）
    assertEquals(0, stream.demandCount.get());
    CompletableFuture<ByteBuffer> readStage = tunnelStream.read().toCompletableFuture();
    // 挂起 read 后才 demand 一次
    assertEquals(1, stream.demandCount.get());

    // 对端提供数据
    stream.inboundQueue.add(new TestData(ByteBuffer.wrap(new byte[] {9, 8}), false));
    stream.listener.onDataAvailable(stream);
    ByteBuffer readBuf = readStage.get();
    assertEquals(2, readBuf.remaining());
    assertEquals(9, readBuf.get());
    assertEquals(8, readBuf.get());

    // 读端正常 EOF
    stream.listener.onHeaders(stream, new HeadersFrame(1, null, null, true));
    assertNull(tunnelStream.read().toCompletableFuture().get());
    assertNull(tunnelStream.read().toCompletableFuture().get());
  }

  @Test
  void writesAndEndOutputBeforeStreamAttachQueueAndExecuteInOrder() throws Exception {
    session.autoAttach = false; // 延迟 attach

    TunnelHttpRequest request = new TunnelHttpRequest("POST", "/delayed", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream tunnelStream = exchange.stream();

    // 在 stream 尚未 attach 前调用 write
    ByteBuffer buf = ByteBuffer.wrap(new byte[] {10, 20});
    CompletableFuture<Void> writeStage = tunnelStream.write(buf).toCompletableFuture();
    assertEquals(2, buf.position()); // 必须推进 position
    assertFalse(writeStage.isDone());

    // 在 stream 尚未 attach 前调用 endOutput
    CompletableFuture<Void> endStage = tunnelStream.endOutput().toCompletableFuture();
    assertFalse(endStage.isDone());

    // 此时 attach stream
    TestStream stream = session.pendingStream;
    session.pendingPromise.succeeded(stream);

    // 此时第一个 write 已被发出
    assertEquals(1, stream.sentFrames.size());
    assertFalse(stream.sentFrames.get(0).isEndStream());
    stream.completeLatestData();
    writeStage.get(); // write 成功完成

    // 随后 endOutput 发送 END_STREAM 帧
    assertEquals(2, stream.sentFrames.size());
    assertTrue(stream.sentFrames.get(1).isEndStream());
    stream.completeLatestData();
    endStage.get(); // endOutput 成功完成
  }

  @Test
  void largeDataStreamingRoundtrip() throws Exception {
    TunnelHttpRequest request = new TunnelHttpRequest("POST", "/large", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    // 发送 500 KiB 数据
    byte[] bigData = new byte[500 * 1024];
    for (int i = 0; i < bigData.length; i++) {
      bigData[i] = (byte) (i & 0xff);
    }
    ByteBuffer buf = ByteBuffer.wrap(bigData);
    CompletableFuture<Void> writeFuture = tunnelStream.write(buf).toCompletableFuture();
    assertEquals(bigData.length, buf.position());
    stream.completeLatestData();
    writeFuture.get();

    // 接收 500 KiB 数据
    CompletableFuture<ByteBuffer> readFuture = tunnelStream.read().toCompletableFuture();
    stream.inboundQueue.add(new TestData(ByteBuffer.wrap(bigData), false));
    stream.listener.onDataAvailable(stream);
    ByteBuffer received = readFuture.get();
    assertEquals(bigData.length, received.remaining());
  }

  @Test
  void openWebSocketRequiresGetAndConnectProtocol() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> tunnel.openWebSocket(new TunnelHttpRequest("POST", "/ws", Map.of())));

    TunnelHttpRequest request =
        new TunnelHttpRequest("GET", "/ws", Map.of("sec-websocket-key", List.of("k1")));
    TunnelExchange exchange = tunnel.openWebSocket(request);

    TestStream stream = session.streamsCreated.get(0);
    assertTrue(stream.headersFrame.getMetaData() instanceof MetaData.ConnectRequest);
    MetaData.ConnectRequest connect = (MetaData.ConnectRequest) stream.headersFrame.getMetaData();
    assertEquals("websocket", connect.getProtocol());
    assertEquals("CONNECT", connect.getMethod());

    MetaData.Response respMeta =
        new MetaData.Response(200, "OK", HttpVersion.HTTP_2, HttpFields.build());
    stream.listener.onHeaders(stream, new HeadersFrame(respMeta, null, false));
    assertEquals(200, exchange.responseHeaders().toCompletableFuture().get().status());
  }

  @Test
  void enforcesSinglePendingPerDirection() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/single", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    CompletableFuture<ByteBuffer> r1 = stream.read().toCompletableFuture();
    assertFalse(r1.isDone());
    assertThrows(IllegalStateException.class, stream::read);

    ByteBuffer buf = ByteBuffer.wrap(new byte[] {1});
    CompletableFuture<Void> w1 = stream.write(buf).toCompletableFuture();
    assertThrows(IllegalStateException.class, () -> stream.write(ByteBuffer.wrap(new byte[] {2})));
  }

  @Test
  void closeCancelsPendingOperations() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/cancel", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    CompletableFuture<ByteBuffer> r1 = stream.read().toCompletableFuture();
    exchange.close();
    assertThrows(CancellationException.class, r1::get);
  }

  @Test
  void readDataNullRedemands() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/null-data", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    CompletableFuture<ByteBuffer> readStage = tunnelStream.read().toCompletableFuture();
    assertEquals(1, stream.demandCount.get());

    // 触发 onDataAvailable 但 readData 返回 null
    stream.listener.onDataAvailable(stream);
    // 应该再次 demand
    assertEquals(2, stream.demandCount.get());
    assertFalse(readStage.isDone());
  }

  @Test
  void emptyDataFrameWithoutEndStreamRedemands() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/empty-data", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    CompletableFuture<ByteBuffer> readStage = tunnelStream.read().toCompletableFuture();
    assertEquals(1, stream.demandCount.get());

    // 传入 0 字节非 endStream 的 DATA 帧
    stream.inboundQueue.add(new TestData(ByteBuffer.allocate(0), false));
    stream.listener.onDataAvailable(stream);

    // 不得完成空缓冲，必须再次 demand
    assertEquals(2, stream.demandCount.get());
    assertFalse(readStage.isDone());
  }

  @Test
  void zeroByteEndStreamCompletesWithNull() throws Exception {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/zero-end", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    CompletableFuture<ByteBuffer> readStage = tunnelStream.read().toCompletableFuture();
    assertEquals(1, stream.demandCount.get());

    // 传入 0 字节且 endStream = true 的 DATA 帧
    stream.inboundQueue.add(new TestData(ByteBuffer.allocate(0), true));
    stream.listener.onDataAvailable(stream);

    // 应直接以 null 完成读取
    assertTrue(readStage.isDone());
    assertNull(readStage.get());
  }

  @Test
  void concurrentReadAndInboundDataNeverReturnsNullFuture() throws Exception {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/concurrent", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    for (int i = 0; i < 50; i++) {
      stream.inboundQueue.add(new TestData(ByteBuffer.wrap(new byte[] {1}), false));
      CompletableFuture<ByteBuffer> readFuture =
          CompletableFuture.supplyAsync(
              () -> {
                var stage = tunnelStream.read();
                assertNotNull(stage, "read() must never return null future");
                return stage.toCompletableFuture().join();
              });
      stream.listener.onDataAvailable(stream);
      ByteBuffer buf = readFuture.get(5, TimeUnit.SECONDS);
      assertNotNull(buf);
      assertEquals(1, buf.remaining());
    }
  }

  @Test
  void sessionClosedFailsActiveExchanges() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/fail", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    CompletableFuture<ByteBuffer> r1 = stream.read().toCompletableFuture();
    tunnel.onSessionClosed(new IOException("conn broke"));

    ExecutionException err = assertThrows(ExecutionException.class, r1::get);
    assertTrue(err.getCause() instanceof IOException);
    assertThrows(IllegalStateException.class, () -> tunnel.openHttp(request));
  }

  @Test
  void requestValidationAndIdentity() {
    assertEquals(IDENTITY, tunnel.identity());
    assertThrows(IllegalArgumentException.class, () -> tunnel.openHttp(null));
    assertThrows(IllegalArgumentException.class, () -> tunnel.openWebSocket(null));
  }

  @Test
  void writeValidationAndEndOutput() throws Exception {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/write-test", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    assertThrows(IllegalArgumentException.class, () -> stream.write(null));
    assertThrows(IllegalArgumentException.class, () -> stream.write(ByteBuffer.allocate(0)));

    CompletableFuture<Void> endFuture = stream.endOutput().toCompletableFuture();
    session.streamsCreated.get(0).completeLatestData();
    endFuture.get(2, TimeUnit.SECONDS);
    // 重复 endOutput 返回相同 completed future
    assertDoesNotThrow(() -> stream.endOutput().toCompletableFuture().get(2, TimeUnit.SECONDS));

    assertThrows(
        IllegalStateException.class, () -> stream.write(ByteBuffer.wrap(new byte[] {1, 2})));
  }

  @Test
  void closeCancelsActiveReadAndWrites() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/cancel-test", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    CompletableFuture<ByteBuffer> readFuture = stream.read().toCompletableFuture();
    exchange.close();

    assertThrows(CancellationException.class, readFuture::get);
  }

  @Test
  void onResetAndOnFailureFailsActiveStream() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/stream-fail", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TestStream stream = session.streamsCreated.get(0);
    TunnelStream tunnelStream = exchange.stream();

    CompletableFuture<ByteBuffer> readFuture = tunnelStream.read().toCompletableFuture();
    stream.listener.onReset(stream, new ResetFrame(1, 8), Callback.NOOP);
    assertThrows(ExecutionException.class, readFuture::get);

    stream.listener.onFailure(stream, 8, "err", new IOException("broken"), Callback.NOOP);

    // 失败后调用 read/write/endOutput 均返回底层 IO 失败，不把底层失败遮盖成 CancellationException
    assertThrows(ExecutionException.class, () -> tunnelStream.read().toCompletableFuture().get());
    assertThrows(
        ExecutionException.class,
        () -> tunnelStream.write(ByteBuffer.wrap(new byte[] {1})).toCompletableFuture().get());
    ExecutionException endErr =
        assertThrows(
            ExecutionException.class, () -> tunnelStream.endOutput().toCompletableFuture().get());
    assertTrue(endErr.getCause() instanceof IOException);
  }

  @Test
  void atomicAvailabilityCheckPreventsRegisteringExchangeDuringConcurrentClose() {
    DaemonEnvironmentTunnel[] holder = new DaemonEnvironmentTunnel[1];
    DaemonEnvironmentTunnel racingTunnel =
        new DaemonEnvironmentTunnel(
            IDENTITY,
            session,
            () -> {
              holder[0].onSessionClosed(new IOException("closed concurrently"));
              return true;
            });
    holder[0] = racingTunnel;

    assertThrows(
        IllegalStateException.class,
        () -> racingTunnel.openHttp(new TunnelHttpRequest("GET", "/race", Map.of())));
    assertEquals(0, session.streamsCreated.size());
  }

  @Test
  void closedStreamRejectsOperationsWithCancellation() {
    TunnelHttpRequest request = new TunnelHttpRequest("GET", "/closed-stream", Map.of());
    TunnelExchange exchange = tunnel.openHttp(request);
    TunnelStream stream = exchange.stream();

    // 先压入一个 pending write
    CompletableFuture<Void> writeFuture =
        stream.write(ByteBuffer.wrap(new byte[] {1, 2})).toCompletableFuture();
    exchange.close();

    // 挂起的写 Future 被 cancel
    assertThrows(CancellationException.class, writeFuture::get);

    // 关闭后后续操作返回 CancellationException
    assertThrows(CancellationException.class, () -> stream.read().toCompletableFuture().get());
    assertThrows(
        CancellationException.class,
        () -> stream.write(ByteBuffer.wrap(new byte[] {1})).toCompletableFuture().get());
    assertThrows(CancellationException.class, () -> stream.endOutput().toCompletableFuture().get());
  }

  /** 对端完全沉默、不完成 reset 回调也不回 RST 时，主动 close 必须立即释放本地状态并安全丢弃迟到帧，同隧道后续交换不受影响。 */
  @Test
  void activeCloseImmediatelyReleasesStateWithoutWaitingForPeerReset() throws Exception {
    TunnelExchange exchange = tunnel.openHttp(new TunnelHttpRequest("POST", "/silent", Map.of()));
    TestStream stream = session.streamsCreated.get(0);
    stream.silentReset = true;
    assertEquals(1, tunnel.activeExchangeCount());

    CompletableFuture<TunnelExchange.Response> headersFuture =
        exchange.responseHeaders().toCompletableFuture();
    CompletableFuture<ByteBuffer> readFuture = exchange.stream().read().toCompletableFuture();
    CompletableFuture<Void> writeFuture =
        exchange.stream().write(ByteBuffer.wrap(new byte[] {1, 2, 3})).toCompletableFuture();
    int demandsBeforeClose = stream.demandCount.get();

    exchange.close();

    // 不依赖 reset 回调或对端 RST，本地登记与全部挂起 Future 立即收敛。
    assertEquals(0, tunnel.activeExchangeCount());
    assertThrows(CancellationException.class, headersFuture::get);
    assertThrows(CancellationException.class, readFuture::get);
    assertThrows(CancellationException.class, writeFuture::get);
    assertEquals(1, stream.resetFrames.size());
    assertEquals(ErrorCode.CANCEL_STREAM_ERROR.code, stream.resetFrames.get(0).getError());

    // 迟到的 HEADERS、DATA、write 回调与 RST 安全丢弃，不再触发 demand。
    MetaData.Response lateResp =
        new MetaData.Response(200, "OK", HttpVersion.HTTP_2, HttpFields.build());
    stream.listener.onHeaders(stream, new HeadersFrame(lateResp, null, false));
    TestData lateData = new TestData(ByteBuffer.wrap(new byte[] {7, 8}), false);
    stream.inboundQueue.add(lateData);
    stream.listener.onDataAvailable(stream);
    assertTrue(lateData.released);
    assertEquals(demandsBeforeClose, stream.demandCount.get());
    stream.completeLatestData();
    stream.listener.onReset(
        stream, new ResetFrame(1, ErrorCode.CANCEL_STREAM_ERROR.code), Callback.NOOP);
    assertEquals(0, tunnel.activeExchangeCount());

    // 同隧道后续新交换照常工作。
    TunnelExchange next = tunnel.openHttp(new TunnelHttpRequest("GET", "/next", Map.of()));
    assertEquals(1, tunnel.activeExchangeCount());
    TestStream nextStream = session.streamsCreated.get(1);
    nextStream.listener.onHeaders(nextStream, new HeadersFrame(lateResp, null, true));
    assertEquals(200, next.responseHeaders().toCompletableFuture().get().status());
    assertNull(next.stream().read().toCompletableFuture().get());
    next.close();
    assertEquals(0, tunnel.activeExchangeCount());
  }

  /** 流尚未 attach 前主动关闭：本地立即注销并取消挂起操作，迟到的 attach 只补发 RST 不保留流也不写排队帧。 */
  @Test
  void activeCloseBeforeStreamAttachImmediatelyReleasesAndResetsLateStream() {
    session.autoAttach = false;
    TunnelExchange exchange =
        tunnel.openHttp(new TunnelHttpRequest("POST", "/pre-attach", Map.of()));
    assertEquals(1, tunnel.activeExchangeCount());

    CompletableFuture<TunnelExchange.Response> headersFuture =
        exchange.responseHeaders().toCompletableFuture();
    CompletableFuture<ByteBuffer> readFuture = exchange.stream().read().toCompletableFuture();
    CompletableFuture<Void> writeFuture =
        exchange.stream().write(ByteBuffer.wrap(new byte[] {4, 5})).toCompletableFuture();
    CompletableFuture<Void> endFuture = exchange.stream().endOutput().toCompletableFuture();

    exchange.close();

    assertEquals(0, tunnel.activeExchangeCount());
    assertThrows(CancellationException.class, headersFuture::get);
    assertThrows(CancellationException.class, readFuture::get);
    assertThrows(CancellationException.class, writeFuture::get);
    assertThrows(CancellationException.class, endFuture::get);

    TestStream lateStream = session.pendingStream;
    lateStream.silentReset = true;
    session.pendingPromise.succeeded(lateStream);

    assertEquals(1, lateStream.resetFrames.size());
    assertEquals(0, lateStream.demandCount.get());
    assertTrue(lateStream.sentFrames.isEmpty());
  }

  /** 主动关闭时已缓存在 unreadBuffer 的未读数据必须立即丢弃，不再被后续 read 返回。 */
  @Test
  void activeCloseDropsUnreadBufferAndCleanCompletionSkipsSpuriousReset() throws Exception {
    TunnelExchange unreadExchange =
        tunnel.openHttp(new TunnelHttpRequest("GET", "/unread", Map.of()));
    TestStream unreadStream = session.streamsCreated.get(0);
    unreadStream.inboundQueue.add(new TestData(ByteBuffer.wrap(new byte[] {9, 9}), false));
    unreadStream.listener.onDataAvailable(unreadStream);

    unreadExchange.close();
    assertEquals(0, tunnel.activeExchangeCount());
    assertThrows(
        CancellationException.class,
        () -> unreadExchange.stream().read().toCompletableFuture().get());

    // 双向均已正常 END_STREAM 后调用 close 不发送多余的 RST_STREAM。
    TunnelExchange cleanExchange =
        tunnel.openHttp(new TunnelHttpRequest("GET", "/clean", Map.of()));
    TestStream cleanStream = session.streamsCreated.get(1);
    CompletableFuture<Void> endFuture = cleanExchange.stream().endOutput().toCompletableFuture();
    cleanStream.completeLatestData();
    endFuture.get(2, TimeUnit.SECONDS);
    cleanStream.listener.onHeaders(cleanStream, new HeadersFrame(1, null, null, true));

    cleanExchange.close();
    assertEquals(0, tunnel.activeExchangeCount());
    assertTrue(cleanStream.resetFrames.isEmpty());
  }

  private static final class TestSession implements Session {
    private final List<TestStream> streamsCreated = new ArrayList<>();
    private boolean autoAttach = true;
    private TestStream pendingStream;
    private Promise<Stream> pendingPromise;

    @Override
    public void newStream(HeadersFrame frame, Promise<Stream> promise, Stream.Listener listener) {
      TestStream stream = new TestStream(frame, listener);
      streamsCreated.add(stream);
      if (autoAttach) {
        promise.succeeded(stream);
      } else {
        pendingStream = stream;
        pendingPromise = promise;
      }
    }

    @Override
    public int priority(PriorityFrame frame, Callback callback) {
      return 0;
    }

    @Override
    public void settings(SettingsFrame frame, Callback callback) {}

    @Override
    public void ping(PingFrame frame, Callback callback) {}

    @Override
    public boolean close(int error, String reason, Callback callback) {
      return true;
    }

    @Override
    public boolean isClosed() {
      return false;
    }

    @Override
    public boolean isPushEnabled() {
      return false;
    }

    @Override
    public Collection<Stream> getStreams() {
      return List.of();
    }

    @Override
    public Stream getStream(int streamId) {
      return null;
    }

    @Override
    public InetSocketAddress getLocalAddress() {
      return null;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
      return null;
    }

    @Override
    public CompletableFuture<Void> shutdown() {
      return CompletableFuture.completedFuture(null);
    }
  }

  private static final class TestData extends Stream.Data {
    private boolean released;

    TestData(ByteBuffer buffer, boolean endStream) {
      super(new DataFrame(1, buffer, endStream));
    }

    @Override
    public boolean release() {
      released = true;
      return super.release();
    }
  }

  private static final class TestStream implements Stream {
    private final HeadersFrame headersFrame;
    private final Stream.Listener listener;
    private final Queue<TestData> inboundQueue = new ArrayDeque<>();
    private final Queue<Callback> writeCallbacks = new ArrayDeque<>();
    private final List<DataFrame> sentFrames = new ArrayList<>();
    private final List<ResetFrame> resetFrames = new ArrayList<>();
    private final AtomicInteger demandCount = new AtomicInteger();
    private boolean silentReset;

    TestStream(HeadersFrame headersFrame, Stream.Listener listener) {
      this.headersFrame = headersFrame;
      this.listener = listener;
    }

    @Override
    public int getId() {
      return 1;
    }

    @Override
    public Stream.Data readData() {
      return inboundQueue.poll();
    }

    @Override
    public void demand() {
      demandCount.incrementAndGet();
    }

    @Override
    public void data(DataFrame frame, Callback callback) {
      sentFrames.add(frame);
      writeCallbacks.add(callback);
    }

    @Override
    public void reset(ResetFrame frame, Callback callback) {
      resetFrames.add(frame);
      if (!silentReset) {
        callback.succeeded();
      }
    }

    void completeLatestData() {
      Callback cb = writeCallbacks.poll();
      if (cb != null) {
        cb.succeeded();
      }
    }

    @Override
    public Stream.Listener getListener() {
      return listener;
    }

    @Override
    public Session getSession() {
      return null;
    }

    @Override
    public void headers(HeadersFrame frame, Callback callback) {}

    @Override
    public void push(PushPromiseFrame frame, Promise<Stream> promise, Listener listener) {}

    @Override
    public Object getAttribute(String name) {
      return null;
    }

    @Override
    public void setAttribute(String name, Object value) {}

    @Override
    public Object removeAttribute(String name) {
      return null;
    }

    @Override
    public boolean isLocal() {
      return true;
    }

    @Override
    public boolean isReset() {
      return false;
    }

    @Override
    public boolean isRemotelyClosed() {
      return false;
    }

    @Override
    public boolean isClosed() {
      return false;
    }

    @Override
    public long getIdleTimeout() {
      return 0;
    }

    @Override
    public void setIdleTimeout(long idleTimeout) {}
  }
}
