package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class ClusterMuxCarrierTest {

  @Test
  void receivesOrderedChunksAndRetainsUnreadBytes() throws Exception {
    ClusterMuxCarrier carrier =
        new ClusterMuxCarrier(ignored -> CompletableFuture.completedFuture(null), () -> {});
    InputStream input = carrier.input();
    assertTrue(carrier.receive(ByteBuffer.allocate(0)));
    assertTrue(carrier.receive(ByteBuffer.wrap(new byte[] {1, 2})));
    assertTrue(carrier.receive(ByteBuffer.wrap(new byte[] {3, 4, 5})));

    assertArrayEquals(new byte[] {1, 2, 3}, input.readNBytes(3));
    byte[] rest = new byte[4];
    assertEquals(2, input.read(rest, 1, 3));
    assertEquals(4, Byte.toUnsignedInt(rest[1]));
    assertEquals(5, Byte.toUnsignedInt(rest[2]));
    assertEquals(0, input.read(rest, 0, 0));
    carrier.close();
    assertEquals(-1, input.read());
    assertFalse(carrier.receive(ByteBuffer.wrap(new byte[] {6})));
    carrier.close();
  }

  @Test
  void rejectsReceiveBufferAndChunkCountLimitsAndDisconnectsOnce() {
    AtomicInteger disconnects = new AtomicInteger();
    ClusterMuxCarrier carrier =
        new ClusterMuxCarrier(
            ignored -> CompletableFuture.completedFuture(null), disconnects::incrementAndGet);
    assertTrue(carrier.receive(ByteBuffer.allocate(ClusterMuxCarrier.MAX_BUFFER)));
    assertFalse(carrier.receive(ByteBuffer.wrap(new byte[] {1})));
    assertEquals(1, disconnects.get());

    ClusterMuxCarrier tooManyChunks =
        new ClusterMuxCarrier(ignored -> CompletableFuture.completedFuture(null), () -> {});
    for (int i = 0; i < 2048; i++) {
      assertTrue(tooManyChunks.receive(ByteBuffer.wrap(new byte[] {1})));
    }
    assertFalse(tooManyChunks.receive(ByteBuffer.wrap(new byte[] {1})));
  }

  @Test
  void rejectsIncompleteRecordAndPropagatesSendFailure() {
    OutputStream noRecord =
        new ClusterMuxCarrier(ignored -> CompletableFuture.completedFuture(null), () -> {})
            .output();
    assertThrows(IOException.class, () -> noRecord.write(1));

    ClusterMuxCarrier carrier =
        new ClusterMuxCarrier(
            ignored -> CompletableFuture.failedFuture(new IOException("send failed")), () -> {});
    IOException failure =
        assertThrows(IOException.class, () -> carrier.output().write(new byte[] {1, 2}));
    assertEquals("Cluster WebSocket write failed", failure.getMessage());
    carrier.close();
    assertThrows(IOException.class, () -> carrier.output().write(new byte[] {3}));
  }

  @Test
  void blockedReaderAndWriterRestoreInterruptStatus() throws Exception {
    ClusterMuxCarrier readerCarrier =
        new ClusterMuxCarrier(ignored -> CompletableFuture.completedFuture(null), () -> {});
    CountDownLatch readerStarted = new CountDownLatch(1);
    AtomicInteger readerInterrupted = new AtomicInteger();
    Thread reader =
        Thread.ofVirtual()
            .start(
                () -> {
                  readerStarted.countDown();
                  try {
                    readerCarrier.input().read();
                  } catch (IOException e) {
                    if (e instanceof InterruptedIOException
                        && Thread.currentThread().isInterrupted()) {
                      readerInterrupted.incrementAndGet();
                    }
                  }
                });
    assertTrue(readerStarted.await(1, TimeUnit.SECONDS));
    reader.interrupt();
    reader.join(1_000);
    assertEquals(1, readerInterrupted.get());

    CountDownLatch sendStarted = new CountDownLatch(1);
    CompletableFuture<Void> pending = new CompletableFuture<>();
    ClusterMuxCarrier writerCarrier =
        new ClusterMuxCarrier(
            data -> {
              sendStarted.countDown();
              return pending;
            },
            () -> {});
    AtomicInteger writerInterrupted = new AtomicInteger();
    Thread writer =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    writerCarrier.output().write(new byte[] {7});
                  } catch (IOException e) {
                    if (e instanceof InterruptedIOException
                        && Thread.currentThread().isInterrupted()) {
                      writerInterrupted.incrementAndGet();
                    }
                  }
                });
    assertTrue(sendStarted.await(1, TimeUnit.SECONDS));
    writer.interrupt();
    writer.join(1_000);
    assertEquals(1, writerInterrupted.get());
    writerCarrier.close();
  }
}
