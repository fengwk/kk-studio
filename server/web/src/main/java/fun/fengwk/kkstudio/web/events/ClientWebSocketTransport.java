package fun.fengwk.kkstudio.web.events;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.StatusCode;

import fun.fengwk.kkstudio.mux.MuxTransport;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Present the binary WebSocket payloads as an ordered, bounded byte stream to Mux. */
final class ClientWebSocketTransport implements MuxTransport {
  private static final int RECEIVE_BYTES = 2 * 1024 * 1024;
  private static final int RECEIVE_CHUNKS = 2048;
  private final Session socket;
  private final long sendTimeoutMillis;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final ArrayDeque<ByteBuffer> inbound = new ArrayDeque<>();
  private int queuedBytes;
  private boolean closed;
  private CompletableFuture<Void> writing;

  ClientWebSocketTransport(Session socket, long sendTimeoutMillis) {
    this.socket = socket;
    this.sendTimeoutMillis = sendTimeoutMillis;
    socket.setMaxBinaryMessageSize(RECEIVE_BYTES);
    // MuxSession owns ping/read-idle liveness; disable Jetty's shorter 30s default timeout.
    socket.setIdleTimeout(Duration.ZERO);
  }

  void receive(ByteBuffer payload) {
    boolean accepted = false;
    lock.lock();
    try {
      int size = payload.remaining();
      if (closed || size == 0) {
        return;
      }
      if (inbound.size() < RECEIVE_CHUNKS && size <= RECEIVE_BYTES - queuedBytes) {
        ByteBuffer copy = ByteBuffer.allocate(size).put(payload.duplicate()).flip();
        inbound.addLast(copy);
        queuedBytes += size;
        changed.signalAll();
        accepted = true;
      }
    } finally {
      lock.unlock();
    }
    if (!accepted) {
      close(StatusCode.TRY_AGAIN_LATER, "Mux receive buffer full");
    }
  }

  @Override
  public InputStream input() {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
      }

      @Override
      public int read(byte[] bytes, int offset, int length) throws IOException {
        lock.lock();
        try {
          if (length == 0) {
            return 0;
          }
          while (inbound.isEmpty() && !closed) {
            try {
              changed.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new InterruptedIOException();
            }
          }
          if (closed) {
            return -1;
          }
          ByteBuffer first = inbound.getFirst();
          int count = Math.min(length, first.remaining());
          first.get(bytes, offset, count);
          if (!first.hasRemaining()) {
            queuedBytes -= inbound.removeFirst().capacity();
          }
          return count;
        } finally {
          lock.unlock();
        }
      }
    };
  }

  @Override
  public OutputStream output() {
    return new OutputStream() {
      @Override
      public void write(int value) throws IOException {
        throw new IOException("Mux must write a complete WebSocket record");
      }

      @Override
      public void write(byte[] bytes, int offset, int length) throws IOException {
        CompletableFuture<Void> sent = new CompletableFuture<>();
        lock.lock();
        try {
          if (closed) {
            throw new IOException("WebSocket closed");
          }
          writing = sent;
        } finally {
          lock.unlock();
        }
        try {
          socket.sendBinary(
              ByteBuffer.wrap(bytes, offset, length),
              Callback.from(() -> sent.complete(null), sent::completeExceptionally));
          sent.get(sendTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException();
        } catch (ExecutionException | TimeoutException e) {
          throw new IOException("Mux WebSocket write failed", e);
        } finally {
          lock.lock();
          try {
            writing = null;
          } finally {
            lock.unlock();
          }
        }
      }
    };
  }

  @Override
  public void close() {
    close(StatusCode.NORMAL, "Mux session ended");
  }

  void close(int code, String reason) {
    CompletableFuture<Void> pendingWrite = null;
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      inbound.clear();
      changed.signalAll();
      pendingWrite = writing;
    } finally {
      lock.unlock();
    }
    if (pendingWrite != null) {
      pendingWrite.completeExceptionally(new IOException("WebSocket closed"));
    }
    socket.close(code, reason, Callback.NOOP);
  }
}
