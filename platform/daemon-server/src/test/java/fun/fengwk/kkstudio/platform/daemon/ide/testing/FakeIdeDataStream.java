package fun.fengwk.kkstudio.platform.daemon.ide.testing;

import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** In-memory full-duplex stream fixture with independent directional FIN and reset behavior. */
public final class FakeIdeDataStream implements EnvironmentIdeStream.DataStream {
  private static final Executor VIRTUAL_EXECUTOR = command -> Thread.ofVirtual().start(command);
  private static final Item EOF = new Item(null, null);

  private final BlockingQueue<Item> inbound = new LinkedBlockingQueue<>();
  private final BlockingQueue<Item> outbound = new LinkedBlockingQueue<>();
  private final AtomicBoolean inputEnded = new AtomicBoolean();
  private final AtomicBoolean outputEnded = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final Peer peer = new Peer();

  @Override
  public CompletionStage<ByteBuffer> read() {
    return CompletableFuture.supplyAsync(() -> take(inbound, inputEnded), VIRTUAL_EXECUTOR);
  }

  @Override
  public CompletionStage<Void> write(ByteBuffer source) {
    byte[] bytes = copy(source);
    return CompletableFuture.runAsync(
        () -> offer(outbound, new Item(bytes, null), outputEnded), VIRTUAL_EXECUTOR);
  }

  @Override
  public CompletionStage<Void> endOutput() {
    return CompletableFuture.runAsync(
        () -> {
          if (outputEnded.compareAndSet(false, true)) {
            outbound.offer(EOF);
          }
        },
        VIRTUAL_EXECUTOR);
  }

  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      IOException failure = new IOException("IDE stream reset");
      inbound.offer(new Item(null, failure));
      outbound.offer(new Item(null, failure));
      inputEnded.set(true);
      outputEnded.set(true);
    }
  }

  public Peer peer() {
    return peer;
  }

  private static byte[] copy(ByteBuffer source) {
    if (source == null || !source.hasRemaining()) {
      throw new IllegalArgumentException("source must contain bytes");
    }
    byte[] bytes = new byte[source.remaining()];
    source.get(bytes);
    return bytes;
  }

  private static void offer(BlockingQueue<Item> queue, Item item, AtomicBoolean ended) {
    if (ended.get()) {
      throw new CompletionException(new IOException("IDE stream direction has ended"));
    }
    queue.offer(item);
  }

  private static ByteBuffer take(BlockingQueue<Item> queue, AtomicBoolean ended) {
    if (ended.get() && queue.isEmpty()) {
      return null;
    }
    try {
      Item item = queue.take();
      if (item == EOF) {
        ended.set(true);
        return null;
      }
      if (item.failure() != null) {
        throw new CompletionException(item.failure());
      }
      return ByteBuffer.wrap(item.bytes());
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new CompletionException(error);
    }
  }

  private record Item(byte[] bytes, IOException failure) {}

  public final class Peer {
    private Peer() {}

    public CompletionStage<ByteBuffer> read() {
      return CompletableFuture.supplyAsync(() -> take(outbound, outputEnded), VIRTUAL_EXECUTOR);
    }

    public CompletionStage<Void> write(ByteBuffer source) {
      return CompletableFuture.runAsync(
          () -> offer(inbound, new Item(copy(source), null), inputEnded), VIRTUAL_EXECUTOR);
    }

    public CompletionStage<Void> endOutput() {
      return CompletableFuture.runAsync(
          () -> {
            if (inputEnded.compareAndSet(false, true)) {
              inbound.offer(EOF);
            }
          },
          VIRTUAL_EXECUTOR);
    }
  }
}
