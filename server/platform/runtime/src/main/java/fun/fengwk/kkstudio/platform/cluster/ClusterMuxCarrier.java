package fun.fengwk.kkstudio.platform.cluster;

import fun.fengwk.kkstudio.mux.MuxTransport;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;

/** Ordered binary WebSocket bytes with bounded receive buffering and one in-flight Mux write. */
public final class ClusterMuxCarrier implements MuxTransport {
  public static final int MAX_BUFFER = 2 * 1024 * 1024;
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final ArrayDeque<ByteBuffer> received = new ArrayDeque<>();
  private final Function<ByteBuffer, CompletableFuture<?>> send;
  private final Runnable disconnect;
  private int buffered;
  private boolean closed;
  private final CompletableFuture<Void> terminated = new CompletableFuture<>();
  private CompletableFuture<?> writing;

  public ClusterMuxCarrier(Function<ByteBuffer, CompletableFuture<?>> send, Runnable disconnect) {
    this.send = send;
    this.disconnect = disconnect;
  }

  public boolean receive(ByteBuffer data) {
    boolean accepted = false;
    lock.lock();
    try {
      int size = data.remaining();
      if (closed) {
        return false;
      }
      if (size == 0) {
        return true;
      }
      if (received.size() < 2048 && size <= MAX_BUFFER - buffered) {
        received.add(ByteBuffer.allocate(size).put(data.duplicate()).flip());
        buffered += size;
        changed.signalAll();
        accepted = true;
      }
    } finally {
      lock.unlock();
    }
    if (accepted) {
      return true;
    }
    close();
    return false;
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
        Objects.checkFromIndexSize(offset, length, bytes.length);
        lock.lock();
        try {
          if (length == 0) {
            return 0;
          }
          while (!closed && received.isEmpty()) {
            try {
              changed.await();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new InterruptedIOException("Interrupted reading cluster WebSocket");
            }
          }
          if (closed) {
            return -1;
          }
          ByteBuffer first = received.getFirst();
          int size = Math.min(length, first.remaining());
          first.get(bytes, offset, size);
          if (!first.hasRemaining()) {
            buffered -= received.removeFirst().capacity();
          }
          return size;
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
        throw new IOException("Expected a complete Mux record");
      }

      @Override
      public void write(byte[] bytes, int offset, int length) throws IOException {
        CompletableFuture<?> sent;
        lock.lock();
        try {
          if (closed) {
            throw new IOException("Cluster WebSocket closed");
          }
          // The socket may retain the buffer past a failed/timed-out write.
          sent = send.apply(ByteBuffer.allocate(length).put(bytes, offset, length).flip());
          writing = sent;
        } finally {
          lock.unlock();
        }
        try {
          sent.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException("Interrupted writing cluster WebSocket");
        } catch (ExecutionException | TimeoutException e) {
          throw new IOException("Cluster WebSocket write failed", e);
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
    CompletableFuture<?> pendingWrite = null;
    lock.lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      received.clear();
      changed.signalAll();
      pendingWrite = writing;
    } finally {
      lock.unlock();
    }
    if (pendingWrite != null) {
      pendingWrite.completeExceptionally(new IOException("Cluster WebSocket closed"));
    }
    try {
      disconnect.run();
    } finally {
      terminated.complete(null);
    }
  }

  void awaitTermination() {
    terminated.join();
  }

  static final class Client implements WebSocket.Listener {
    private final Consumer<ClusterMuxCarrier> opened;
    private ClusterMuxCarrier carrier;

    Client(Consumer<ClusterMuxCarrier> opened) {
      this.opened = opened;
    }

    @Override
    public void onOpen(WebSocket socket) {
      carrier = new ClusterMuxCarrier(data -> socket.sendBinary(data, true), socket::abort);
      opened.accept(carrier);
      if (!socket.isInputClosed()) {
        socket.request(1);
      }
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
      if (carrier.receive(data)) {
        socket.request(1);
      }
      return null;
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
      carrier.close();
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
      carrier.close();
      return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
      if (carrier != null) {
        carrier.close();
      }
    }
  }
}
