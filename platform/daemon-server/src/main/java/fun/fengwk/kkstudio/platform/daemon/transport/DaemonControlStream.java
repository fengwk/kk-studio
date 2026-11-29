package fun.fengwk.kkstudio.platform.daemon.transport;

import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.Scheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Error;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonControlChannel;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonOfferResult;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonSession;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 承载单个 Daemon {@code POST /control} HTTP/2 流的双向控制信道。
 *
 * <p>遵循控制信道契约：256 帧 / 16 MiB 出站容量预算、10s 写入截止时间、增量长度前缀成帧与锁外按序交付、绑定前不预读、 并在 {@code closeAfterFlush()}
 * 时等待 {@code END_STREAM} 完成回调（受同一 10s 写入截止时间约束）后再关闭会话。
 *
 * <p>控制流与所属 HTTP/2 连接同生命周期：{@link #close()}、写超时、写失败、对端 reset 或流失败都在本地立即终止信道，
 * 清空出站队列并取消全部在途及排队帧的超时任务、通知核心会话并关闭整条连接，不等待对端对任何帧作出回应；终止后迟到的入站帧一律丢弃。
 */
public class DaemonControlStream implements DaemonControlChannel {

  private static final Logger log = LoggerFactory.getLogger(DaemonControlStream.class);

  public static final int MAX_PENDING_FRAMES = 256;

  /** 出站队列的字节预算；按成帧后的长度计入，因此单帧消息不超过该预算减长度前缀。 */
  public static final int MAX_PENDING_BYTES = 16 * 1024 * 1024;

  public static final Duration WRITE_DEADLINE = Duration.ofSeconds(10);

  private final DaemonConnectionIdentity identity;
  private final Stream stream;
  private final Runnable sessionCloser;
  private final Runnable sessionDrainer;
  private final Scheduler scheduler;
  private final Object lock = new Object();

  private final Queue<QueuedFrame> outboundQueue = new ArrayDeque<>();
  private final ControlFrameDecoder decoder = new ControlFrameDecoder();

  private DaemonSession daemonSession;
  private QueuedFrame activeFrame;
  private Scheduler.Task endStreamTimeoutTask;
  private int pendingFrames;
  private long pendingBytes;
  private boolean flushing;
  private boolean closed;
  private boolean draining;
  private final AtomicBoolean sessionClosedNotified = new AtomicBoolean(false);

  public DaemonControlStream(
      DaemonConnectionIdentity identity,
      Stream stream,
      Runnable sessionCloser,
      Runnable sessionDrainer,
      Scheduler scheduler) {
    this.identity = Objects.requireNonNull(identity, "identity must not be null");
    this.stream = Objects.requireNonNull(stream, "stream must not be null");
    this.sessionCloser = Objects.requireNonNull(sessionCloser, "sessionCloser must not be null");
    this.sessionDrainer = Objects.requireNonNull(sessionDrainer, "sessionDrainer must not be null");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
  }

  /** 关联核心环境会话并触发首次需求。在绑定前不得 demand，以防丢弃入站帧；若流已提前关闭则立即补发关闭通知且不再 demand。 */
  public void bindSession(DaemonSession daemonSession) {
    Objects.requireNonNull(daemonSession, "daemonSession must not be null");
    boolean alreadyClosed;
    synchronized (lock) {
      this.daemonSession = daemonSession;
      alreadyClosed = closed;
    }
    if (alreadyClosed) {
      notifyClosed();
      return;
    }
    stream.demand();
  }

  @Override
  public DaemonOfferResult offer(Envelope envelope) {
    Objects.requireNonNull(envelope, "envelope must not be null");
    byte[] frameBytes = ControlProtocolCodec.encodeFrame(envelope);
    QueuedFrame toSend;
    synchronized (lock) {
      if (closed || draining) {
        return DaemonOfferResult.CLOSED;
      }
      if (pendingFrames + 1 > MAX_PENDING_FRAMES
          || pendingBytes + frameBytes.length > MAX_PENDING_BYTES) {
        return DaemonOfferResult.BUSY;
      }
      enqueueFrameLocked(frameBytes);
      toSend = pollNextFrameLocked();
    }
    if (toSend != null) {
      sendFrame(toSend);
    }
    return DaemonOfferResult.ACCEPTED;
  }

  private void enqueueFrameLocked(byte[] frameBytes) {
    QueuedFrame frame = new QueuedFrame(frameBytes);
    Scheduler.Task timeoutTask =
        scheduler.schedule(
            () -> onFrameTimeout(frame), WRITE_DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
    frame.setTimeoutTask(timeoutTask);

    outboundQueue.add(frame);
    pendingFrames++;
    pendingBytes += frameBytes.length;
  }

  private void onFrameTimeout(QueuedFrame frame) {
    log.error("Control frame write timed out after 10s on stream {}", stream.getId());
    terminate();
  }

  private void onEndStreamTimeout() {
    log.error("Control END_STREAM write timed out after 10s on stream {}", stream.getId());
    terminate();
  }

  @Override
  public void drain() {
    sessionDrainer.run();
  }

  @Override
  public void closeAfterFlush() {
    boolean shouldSendEnd = false;
    synchronized (lock) {
      if (closed || draining) {
        return;
      }
      draining = true;
      if (pendingFrames == 0 && !flushing) {
        flushing = true;
        shouldSendEnd = true;
      }
    }
    if (shouldSendEnd) {
      sendEndStream();
    }
  }

  /** 立即在本地终止信道并关闭所属连接；连接关闭会一并结束本流，因此不单独发送 RST_STREAM。 */
  @Override
  public void close() {
    terminate();
  }

  private void clearPendingLocked() {
    if (activeFrame != null) {
      activeFrame.cancelTimeout();
      activeFrame = null;
    }
    if (endStreamTimeoutTask != null) {
      endStreamTimeoutTask.cancel();
      endStreamTimeoutTask = null;
    }
    while (!outboundQueue.isEmpty()) {
      QueuedFrame frame = outboundQueue.poll();
      frame.cancelTimeout();
    }
    pendingFrames = 0;
    pendingBytes = 0;
    flushing = false;
  }

  private QueuedFrame pollNextFrameLocked() {
    if (flushing || closed || outboundQueue.isEmpty()) {
      return null;
    }
    flushing = true;
    QueuedFrame next = outboundQueue.poll();
    pendingFrames--;
    pendingBytes -= next.bytes.length;
    activeFrame = next;
    return next;
  }

  private void sendFrame(QueuedFrame next) {
    stream.data(
        new DataFrame(stream.getId(), ByteBuffer.wrap(next.bytes), false),
        Callback.from(
            () -> {
              next.cancelTimeout();
              onFlushSuccess(next);
            },
            failure -> {
              next.cancelTimeout();
              onFlushFailure(next, failure);
            }));
  }

  private void onFlushSuccess(QueuedFrame completed) {
    QueuedFrame next = null;
    boolean shouldSendEnd = false;
    synchronized (lock) {
      if (activeFrame == completed) {
        activeFrame = null;
      }
      flushing = false;
      if (closed) {
        return;
      }
      if (!outboundQueue.isEmpty()) {
        next = pollNextFrameLocked();
      } else if (draining) {
        flushing = true;
        shouldSendEnd = true;
      }
    }
    if (next != null) {
      sendFrame(next);
    } else if (shouldSendEnd) {
      sendEndStream();
    }
  }

  private void sendEndStream() {
    Scheduler.Task timeoutTask;
    synchronized (lock) {
      if (closed) {
        return;
      }
      timeoutTask =
          scheduler.schedule(
              this::onEndStreamTimeout, WRITE_DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
      endStreamTimeoutTask = timeoutTask;
    }
    stream.data(
        new DataFrame(stream.getId(), BufferUtil.EMPTY_BUFFER, true),
        Callback.from(
            () -> {
              cancelEndStreamTimeout(timeoutTask);
              terminate();
            },
            failure -> {
              cancelEndStreamTimeout(timeoutTask);
              log.warn("Failed to send END_STREAM on control stream", failure);
              terminate();
            }));
  }

  private void cancelEndStreamTimeout(Scheduler.Task task) {
    synchronized (lock) {
      if (endStreamTimeoutTask == task) {
        endStreamTimeoutTask = null;
      }
    }
    task.cancel();
  }

  private void onFlushFailure(QueuedFrame failed, Throwable failure) {
    synchronized (lock) {
      if (activeFrame == failed) {
        activeFrame = null;
      }
    }
    log.warn("Failed to write control frame on stream {}", stream.getId(), failure);
    terminate();
  }

  /** 唯一的终止入口：只生效一次，清空出站队列并取消全部写超时，随后通知核心会话并关闭所属连接。 */
  private void terminate() {
    synchronized (lock) {
      if (closed) {
        return;
      }
      closed = true;
      clearPendingLocked();
    }
    try {
      notifyClosed();
    } finally {
      sessionCloser.run();
    }
  }

  private boolean isClosed() {
    synchronized (lock) {
      return closed;
    }
  }

  private void notifyClosed() {
    DaemonSession target;
    synchronized (lock) {
      target = daemonSession;
    }
    if (target != null && sessionClosedNotified.compareAndSet(false, true)) {
      target.closed();
    }
  }

  /** 处理对端关闭流：正在排空写尾帧时只通知核心会话，其余情况立即终止并关闭连接。 */
  private void onPeerClose() {
    boolean isDraining;
    synchronized (lock) {
      if (closed) {
        return;
      }
      isDraining = draining;
    }
    if (isDraining) {
      notifyClosed();
    } else {
      terminate();
    }
  }

  /** 把协议违规以 ERROR 信封回给对端，说明只包含固定的判定结果。 */
  private Envelope protocolError(String message) {
    return Envelope.newBuilder()
        .setMessageType(MessageType.ERROR)
        .setEnvironmentId(identity.environmentId().value().toString())
        .setError(Error.newBuilder().setMessage(message).build())
        .build();
  }

  /**
   * 读出当前可用的全部 DATA 帧并解帧；遇到关闭、endStream 或首个协议违规即停止解码。
   *
   * <p>解帧状态（长度缓冲、正文缓冲、已填充字节数）由 {@code lock} 保护：数据回调可能由不同线程先后执行，必须与其它持有同一把锁的路径保持可见性。
   * 信道已关闭或本轮已发现违规时仍释放底层缓冲，但不再解码。
   */
  private InboundBatch readAvailable(Stream source) {
    List<Envelope> envelopes = new ArrayList<>();
    ControlFrameDecoder.ProtocolViolation violation = new ControlFrameDecoder.ProtocolViolation();
    boolean peerEnded = false;
    while (true) {
      Stream.Data data = source.readData();
      if (data == null) {
        break;
      }
      boolean skip;
      synchronized (lock) {
        skip = closed || draining;
        if (!skip && violation.message() == null) {
          envelopes.addAll(decoder.accept(data.frame().getByteBuffer(), violation));
        }
      }
      boolean endStream = data.frame().isEndStream();
      data.release();
      if (skip) {
        continue;
      }
      if (endStream) {
        peerEnded = true;
        break;
      }
      if (violation.message() != null) {
        break;
      }
    }
    return new InboundBatch(envelopes, violation.message(), peerEnded);
  }

  /**
   * 锁外按到达顺序交付；交付途中若信道已关闭则立即停止。
   *
   * <p>绑定前不 demand，因此进入数据回调时会话必然已就绪；这里读一次引用即可，避免在交付期间持有锁。
   */
  private void deliver(List<Envelope> envelopes) {
    DaemonSession currentSession;
    synchronized (lock) {
      currentSession = daemonSession;
    }
    if (currentSession == null) {
      return;
    }
    for (Envelope envelope : envelopes) {
      if (isClosed()) {
        return;
      }
      currentSession.receive(envelope);
    }
  }

  public Stream.Listener listener() {
    return new Stream.Listener() {
      @Override
      public void onDataAvailable(Stream source) {
        InboundBatch batch = readAvailable(source);
        deliver(batch.envelopes());
        if (isClosed()) {
          return;
        }
        if (batch.violation() != null) {
          log.warn("Control stream protocol violation: {}", batch.violation());
          offer(protocolError(batch.violation()));
          closeAfterFlush();
          return;
        }
        if (batch.peerEnded()) {
          onPeerClose();
          return;
        }
        synchronized (lock) {
          if (daemonSession != null && !closed && !draining) {
            source.demand();
          }
        }
      }

      @Override
      public void onReset(Stream source, ResetFrame frame, Callback callback) {
        log.warn("Control stream {} reset by peer: {}", source.getId(), frame.getError());
        terminate();
        callback.succeeded();
      }

      @Override
      public void onFailure(
          Stream source, int error, String reason, Throwable failure, Callback callback) {
        log.warn("Control stream {} failed: {}", source.getId(), reason, failure);
        terminate();
        callback.succeeded();
      }
    };
  }

  private static final class QueuedFrame {
    final byte[] bytes;
    private Scheduler.Task timeoutTask;

    QueuedFrame(byte[] bytes) {
      this.bytes = bytes;
    }

    void setTimeoutTask(Scheduler.Task task) {
      this.timeoutTask = task;
    }

    void cancelTimeout() {
      if (timeoutTask != null) {
        timeoutTask.cancel();
        timeoutTask = null;
      }
    }
  }

  /** 一次数据回调读到的结果：已解出的信封、首个违规说明（可为 null）与对端是否已结束。 */
  private record InboundBatch(List<Envelope> envelopes, String violation, boolean peerEnded) {}
}
