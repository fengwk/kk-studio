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

/** Present the binary WebSocket payloads as an ordered, bounded byte stream to Mux. */
final class ClientWebSocketTransport implements MuxTransport {
  private static final int RECEIVE_BYTES = 2 * 1024 * 1024;
  private static final int RECEIVE_CHUNKS = 2048;
  private final Session socket;
  private final long sendTimeoutMillis;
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
    synchronized (this) {
      int size = payload.remaining();
      if (closed || size == 0) {
        return;
      }
      if (inbound.size() < RECEIVE_CHUNKS && size <= RECEIVE_BYTES - queuedBytes) {
        ByteBuffer copy = ByteBuffer.allocate(size).put(payload.duplicate()).flip();
        inbound.addLast(copy);
        queuedBytes += size;
        notifyAll();
        return;
      }
    }
    close(StatusCode.TRY_AGAIN_LATER, "Mux receive buffer full");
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
        synchronized (ClientWebSocketTransport.this) {
          if (length == 0) {
            return 0;
          }
          while (inbound.isEmpty() && !closed) {
            try {
              ClientWebSocketTransport.this.wait();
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
        synchronized (ClientWebSocketTransport.this) {
          if (closed) {
            throw new IOException("WebSocket closed");
          }
          writing = sent;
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
          synchronized (ClientWebSocketTransport.this) {
            writing = null;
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
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      inbound.clear();
      notifyAll();
      if (writing != null) {
        writing.completeExceptionally(new IOException("WebSocket closed"));
      }
    }
    socket.close(code, reason, Callback.NOOP);
  }
}
