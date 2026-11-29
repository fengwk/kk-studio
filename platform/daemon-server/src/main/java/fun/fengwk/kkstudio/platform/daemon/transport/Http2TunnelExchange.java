package fun.fengwk.kkstudio.platform.daemon.transport;

import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.ErrorCode;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.util.BufferUtil;
import org.eclipse.jetty.util.Callback;

import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelExchange;
import fun.fengwk.kkstudio.platform.daemon.tunnel.TunnelStream;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * 单条数据面 HTTP/2 流上的隧道交换。
 *
 * <p>每个方向最多一个未完成操作：读在挂起时才 demand，写在流 attach 前先排队；半关闭只关闭输出方向，入站 EOF 之后的读一律返回 {@code null}。
 *
 * <p>所有终止（对端 reset、传输失败、会话断开、本地主动关闭）都收敛到同一处并只生效一次：先在本地完成未决 future、丢弃未读缓冲、清除流引用并从所属隧道注销，
 * 主动关闭再向仍未结束的流发送 RST_STREAM。本地释放不等待 RST_STREAM 写出或对端回应；终止后迟到的帧与回调一律丢弃。
 */
final class Http2TunnelExchange implements TunnelExchange, TunnelStream {

  private final Consumer<Http2TunnelExchange> onFinished;
  private final CompletableFuture<Response> responseHeadersFuture = new CompletableFuture<>();
  private final Object streamLock = new Object();
  private final Queue<PendingWrite> pendingWrites = new ArrayDeque<>();

  private Stream stream;

  /** 终止原因；非 {@code null} 即已终止：本地关闭为 {@link CancellationException}，其余为底层失败。 */
  private Throwable terminal;

  private boolean eof;
  private boolean outputEnded;
  private boolean writing;

  private CompletableFuture<ByteBuffer> pendingRead;
  private ByteBuffer unreadBuffer;
  private CompletableFuture<Void> activeWriteFuture;
  private CompletableFuture<Void> endOutputFuture;

  Http2TunnelExchange(Consumer<Http2TunnelExchange> onFinished) {
    this.onFinished = Objects.requireNonNull(onFinished, "onFinished must not be null");
  }

  void attachStream(Stream attached) {
    boolean resetLateStream = false;
    boolean shouldDemand = false;
    PendingWrite firstWrite = null;
    synchronized (streamLock) {
      if (terminal != null) {
        resetLateStream = !attached.isClosed();
      } else {
        this.stream = attached;
        shouldDemand = pendingRead != null;
        firstWrite = pollNextWriteLocked();
      }
    }
    if (resetLateStream) {
      attached.reset(
          new ResetFrame(attached.getId(), ErrorCode.CANCEL_STREAM_ERROR.code), Callback.NOOP);
      return;
    }
    if (shouldDemand) {
      attached.demand();
    }
    if (firstWrite != null) {
      sendWrite(attached, firstWrite);
    }
  }

  /** 以底层失败终止交换；流已由传输层结束，无需再发送 RST_STREAM。 */
  void failStream(Throwable failure) {
    terminate(failure, false);
  }

  /**
   * 唯一的终止入口。
   *
   * <p>锁内登记终止原因并摘下全部未决操作、未读缓冲与流引用；锁外完成 future、从隧道注销，最后按需发送 RST_STREAM。RST_STREAM 的写出结果不影响本地状态。
   */
  private void terminate(Throwable cause, boolean resetStream) {
    CompletableFuture<ByteBuffer> readToFail;
    List<CompletableFuture<Void>> writesToFail = new ArrayList<>();
    CompletableFuture<Void> endOutputToFail;
    Stream s;
    boolean shouldReset;
    synchronized (streamLock) {
      if (terminal != null) {
        return;
      }
      terminal = cause;
      readToFail = pendingRead;
      pendingRead = null;
      unreadBuffer = null;
      if (activeWriteFuture != null) {
        writesToFail.add(activeWriteFuture);
        activeWriteFuture = null;
      }
      while (!pendingWrites.isEmpty()) {
        writesToFail.add(pendingWrites.poll().future);
      }
      endOutputToFail = endOutputFuture;
      endOutputFuture = null;
      s = stream;
      stream = null;
      shouldReset = resetStream && s != null && !(eof && outputEnded) && !s.isClosed();
    }

    responseHeadersFuture.completeExceptionally(cause);
    if (readToFail != null) {
      readToFail.completeExceptionally(cause);
    }
    for (CompletableFuture<Void> wf : writesToFail) {
      wf.completeExceptionally(cause);
    }
    if (endOutputToFail != null) {
      endOutputToFail.completeExceptionally(cause);
    }
    onFinished.accept(this);
    if (shouldReset) {
      s.reset(new ResetFrame(s.getId(), ErrorCode.CANCEL_STREAM_ERROR.code), Callback.NOOP);
    }
  }

  Stream.Listener listener() {
    return new Stream.Listener() {
      @Override
      public void onHeaders(Stream source, HeadersFrame frame) {
        if (isTerminated()) {
          return;
        }
        MetaData metaData = frame.getMetaData();
        if (metaData instanceof MetaData.Response response) {
          int status = response.getStatus();
          if (status >= 100 && status < 200) {
            // 跳过 1xx 信息响应（如 100 Continue）
            return;
          }
          Map<String, List<String>> headers = new LinkedHashMap<>();
          response
              .getHttpFields()
              .forEach(
                  field ->
                      headers
                          .computeIfAbsent(
                              field.getName().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                          .add(field.getValue()));
          responseHeadersFuture.complete(new Response(status, headers));
        }
        if (frame.isEndStream()) {
          onInboundEof();
        }
      }

      @Override
      public void onDataAvailable(Stream source) {
        if (isTerminated()) {
          discardAvailableData(source);
          return;
        }
        Stream.Data data = source.readData();
        if (data == null) {
          if (!isTerminated()) {
            source.demand();
          }
          return;
        }
        ByteBuffer buffer = data.frame().getByteBuffer();
        int remaining = buffer.remaining();
        boolean endStream = data.frame().isEndStream();
        byte[] bytes = new byte[remaining];
        buffer.get(bytes);
        data.release();

        if (remaining == 0) {
          if (endStream) {
            onInboundEof();
          } else if (!isTerminated()) {
            source.demand();
          }
          return;
        }

        CompletableFuture<ByteBuffer> toComplete = null;
        ByteBuffer payload = ByteBuffer.wrap(bytes);

        synchronized (streamLock) {
          if (terminal != null) {
            // 终止后迟到的数据直接丢弃
            return;
          }
          if (pendingRead != null) {
            toComplete = pendingRead;
            pendingRead = null;
          } else {
            unreadBuffer = payload;
          }
          if (endStream) {
            eof = true;
          }
        }

        if (toComplete != null) {
          toComplete.complete(payload);
        }
      }

      @Override
      public void onReset(Stream source, ResetFrame frame, Callback callback) {
        failStream(new IOException("stream reset by peer: " + frame.getError()));
        callback.succeeded();
      }

      @Override
      public void onFailure(
          Stream source, int error, String reason, Throwable failure, Callback callback) {
        failStream(failure != null ? failure : new IOException(reason));
        callback.succeeded();
      }
    };
  }

  private static void discardAvailableData(Stream source) {
    Stream.Data data;
    while ((data = source.readData()) != null) {
      data.release();
    }
  }

  private boolean isTerminated() {
    synchronized (streamLock) {
      return terminal != null;
    }
  }

  private void onInboundEof() {
    CompletableFuture<ByteBuffer> toComplete = null;
    synchronized (streamLock) {
      if (terminal != null) {
        return;
      }
      eof = true;
      if (pendingRead != null && unreadBuffer == null) {
        toComplete = pendingRead;
        pendingRead = null;
      }
    }
    if (toComplete != null) {
      toComplete.complete(null);
    }
  }

  @Override
  public CompletionStage<Response> responseHeaders() {
    return responseHeadersFuture;
  }

  @Override
  public TunnelStream stream() {
    return this;
  }

  @Override
  public CompletionStage<ByteBuffer> read() {
    CompletableFuture<ByteBuffer> future;
    Stream s;
    synchronized (streamLock) {
      if (terminal != null) {
        return CompletableFuture.failedFuture(terminal);
      }
      if (pendingRead != null) {
        throw new IllegalStateException("a read operation is already pending");
      }
      if (unreadBuffer != null) {
        ByteBuffer data = unreadBuffer;
        unreadBuffer = null;
        return CompletableFuture.completedFuture(data);
      }
      if (eof) {
        return CompletableFuture.completedFuture(null);
      }

      pendingRead = new CompletableFuture<>();
      future = pendingRead;
      s = stream;
    }

    if (s != null) {
      s.demand();
    }
    return future;
  }

  @Override
  public CompletionStage<Void> write(ByteBuffer source) {
    if (source == null || !source.hasRemaining()) {
      throw new IllegalArgumentException("source must not be null and must have remaining bytes");
    }
    CompletableFuture<Void> writeFuture = new CompletableFuture<>();
    Stream s = null;
    PendingWrite toSend = null;
    synchronized (streamLock) {
      if (terminal != null) {
        return CompletableFuture.failedFuture(terminal);
      }
      if (outputEnded || endOutputFuture != null) {
        throw new IllegalStateException("output direction has already been closed");
      }
      if (activeWriteFuture != null || !pendingWrites.isEmpty()) {
        throw new IllegalStateException("a write operation is already pending");
      }

      int remaining = source.remaining();
      byte[] copy = new byte[remaining];
      source.get(copy); // 成功推进 position 到 limit

      PendingWrite pw = new PendingWrite(ByteBuffer.wrap(copy), writeFuture, false);
      pendingWrites.add(pw);

      if (stream != null && !writing) {
        s = stream;
        toSend = pollNextWriteLocked();
      }
    }
    if (toSend != null) {
      sendWrite(s, toSend);
    }
    return writeFuture;
  }

  @Override
  public CompletionStage<Void> endOutput() {
    Stream s = null;
    PendingWrite toSend = null;
    CompletableFuture<Void> future;
    synchronized (streamLock) {
      if (terminal != null) {
        return CompletableFuture.failedFuture(terminal);
      }
      if (endOutputFuture != null) {
        return endOutputFuture;
      }
      if (outputEnded) {
        return CompletableFuture.completedFuture(null);
      }

      endOutputFuture = new CompletableFuture<>();
      future = endOutputFuture;
      PendingWrite pw = new PendingWrite(BufferUtil.EMPTY_BUFFER, endOutputFuture, true);
      pendingWrites.add(pw);

      if (stream != null && !writing) {
        s = stream;
        toSend = pollNextWriteLocked();
      }
    }
    if (toSend != null) {
      sendWrite(s, toSend);
    }
    return future;
  }

  private PendingWrite pollNextWriteLocked() {
    if (writing || terminal != null || pendingWrites.isEmpty() || stream == null) {
      return null;
    }
    writing = true;
    PendingWrite pw = pendingWrites.poll();
    activeWriteFuture = pw.future;
    return pw;
  }

  private void sendWrite(Stream target, PendingWrite pw) {
    target.data(
        new DataFrame(target.getId(), pw.buffer, pw.isEndStream),
        Callback.from(
            () -> {
              CompletableFuture<Void> done;
              Stream nextStream = null;
              PendingWrite next = null;
              synchronized (streamLock) {
                writing = false;
                done = activeWriteFuture;
                activeWriteFuture = null;
                if (terminal == null) {
                  if (pw.isEndStream) {
                    outputEnded = true;
                    endOutputFuture = null;
                  }
                  next = pollNextWriteLocked();
                  if (next != null) {
                    nextStream = stream;
                  }
                }
              }
              if (done != null) {
                done.complete(null);
              }
              if (next != null && nextStream != null) {
                sendWrite(nextStream, next);
              }
            },
            error -> {
              CompletableFuture<Void> fail;
              synchronized (streamLock) {
                writing = false;
                fail = activeWriteFuture;
                activeWriteFuture = null;
              }
              if (fail != null) {
                fail.completeExceptionally(error);
              }
              failStream(error);
            }));
  }

  /** 取消整个交换：本地状态立即释放，随后向仍未结束的流发送 RST_STREAM。 */
  @Override
  public void close() {
    terminate(new CancellationException("tunnel stream closed"), true);
  }

  private record PendingWrite(
      ByteBuffer buffer, CompletableFuture<Void> future, boolean isEndStream) {}
}
