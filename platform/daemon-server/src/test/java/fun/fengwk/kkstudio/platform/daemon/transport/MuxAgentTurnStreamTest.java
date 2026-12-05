package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnAck;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnEvent;
import fun.fengwk.kkstudio.platform.daemon.protocol.AgentTurnOpen;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

class MuxAgentTurnStreamTest {
  @Test
  void readsConsecutiveEventsAndOnlyExplicitlyAcknowledgesCommittedCursor() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      CompletableFuture<Void> peerDone = new CompletableFuture<>();
      CountDownLatch subscriptionClosed = new CountDownLatch(1);
      Thread peerThread =
          Thread.startVirtualThread(
              () -> {
                try (Socket socket = listener.accept();
                    MuxSession peer = MuxSession.plaintext(carrier(socket), false)) {
                  MuxStream stream = peer.accept();
                  assertEquals("agent-turn", stream.name());
                  assertEquals(Long.MAX_VALUE, readOpen(stream.parameters()).getCommittedCursor());
                  stream.acknowledge(new byte[0]);
                  writeMessage(
                      stream,
                      AgentTurnEvent.newBuilder()
                          .setTurnId("turn-1")
                          .setStreamEpoch("epoch-1")
                          .setCursor(Long.MIN_VALUE)
                          .setRuntimeEventJson("{}")
                          .build()
                          .toByteArray());
                  assertTrue(subscriptionClosed.await(5, TimeUnit.SECONDS));
                  AgentTurnAck ack = readAck(stream);
                  assertEquals(Long.MIN_VALUE, ack.getCommittedCursor());
                  assertEquals(-1, stream.input().read());
                  peerDone.complete(null);
                } catch (Throwable error) {
                  peerDone.completeExceptionally(error);
                }
              });
      try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
          MuxSession session = MuxSession.plaintext(carrier(socket), true)) {
        try (MuxAgentTurnStream stream =
            MuxAgentTurnStream.open(
                session,
                AgentTurnOpen.newBuilder()
                    .setTurnId("turn-1")
                    .setExecutionId("exec-1")
                    .setStreamEpoch("epoch-1")
                    .setCommittedCursor(Long.MAX_VALUE)
                    .build())) {
          AgentTurnEvent event = stream.readEvent();
          assertEquals(Long.MIN_VALUE, event.getCursor());
          assertEquals(Long.MAX_VALUE, stream.acknowledgedCursor());
          stream.acknowledge(Long.MIN_VALUE);
          assertEquals(Long.MIN_VALUE, stream.acknowledgedCursor());
          stream.acknowledge(Long.MIN_VALUE);
          assertThrows(IllegalArgumentException.class, () -> stream.acknowledge(Long.MAX_VALUE));
          stream.finish();
        }
        subscriptionClosed.countDown();
        peerDone.get(5, TimeUnit.SECONDS);
      }
      peerThread.join();
    }
  }

  @Test
  void rejectsEventFromWrongEpochOrNonConsecutiveCursor() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      CompletableFuture<Void> peerDone = new CompletableFuture<>();
      Thread.startVirtualThread(
          () -> {
            try (Socket socket = listener.accept();
                MuxSession peer = MuxSession.plaintext(carrier(socket), false)) {
              MuxStream stream = peer.accept();
              stream.acknowledge(new byte[0]);
              writeMessage(
                  stream,
                  AgentTurnEvent.newBuilder()
                      .setTurnId("turn-1")
                      .setStreamEpoch("wrong-epoch")
                      .setCursor(2)
                      .setRuntimeEventJson("{}")
                      .build()
                      .toByteArray());
              peerDone.complete(null);
            } catch (Throwable error) {
              peerDone.completeExceptionally(error);
            }
          });
      try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
          MuxSession session = MuxSession.plaintext(carrier(socket), true);
          MuxAgentTurnStream stream =
              MuxAgentTurnStream.open(
                  session,
                  AgentTurnOpen.newBuilder()
                      .setTurnId("turn-1")
                      .setExecutionId("exec-1")
                      .setStreamEpoch("epoch-1")
                      .setCommittedCursor(Long.MAX_VALUE)
                      .build())) {
        assertThrows(IOException.class, stream::readEvent);
      }
      peerDone.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void closeResetsAStreamWhileReadIsBlocked() throws Exception {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      CountDownLatch peerReady = new CountDownLatch(1);
      CompletableFuture<Void> peerDone = new CompletableFuture<>();
      Thread.startVirtualThread(
          () -> {
            try (Socket socket = listener.accept();
                MuxSession peer = MuxSession.plaintext(carrier(socket), false)) {
              MuxStream stream = peer.accept();
              stream.acknowledge(new byte[0]);
              peerReady.countDown();
              stream.input().read();
              throw new AssertionError("reset stream unexpectedly returned data");
            } catch (IOException expected) {
              peerDone.complete(null);
            } catch (Throwable error) {
              peerDone.completeExceptionally(error);
            }
          });
      try (Socket socket = new Socket("127.0.0.1", listener.getLocalPort());
          MuxSession session = MuxSession.plaintext(carrier(socket), true);
          MuxAgentTurnStream subscription =
              MuxAgentTurnStream.open(
                  session,
                  AgentTurnOpen.newBuilder()
                      .setTurnId("turn-blocked")
                      .setExecutionId("exec-blocked")
                      .setStreamEpoch("epoch-blocked")
                      .build())) {
        assertTrue(peerReady.await(2, TimeUnit.SECONDS));
        AtomicReference<Thread> readerThread = new AtomicReference<>();
        CompletableFuture<IOException> readFailure = new CompletableFuture<>();
        Thread reader =
            Thread.startVirtualThread(
                () -> {
                  readerThread.set(Thread.currentThread());
                  try {
                    subscription.readEvent();
                    readFailure.completeExceptionally(
                        new AssertionError("blocked read unexpectedly returned data"));
                  } catch (IOException error) {
                    readFailure.complete(error);
                  }
                });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while ((readerThread.get() == null || readerThread.get().getState() != Thread.State.WAITING)
            && System.nanoTime() < deadline) {
          Thread.sleep(1);
        }
        assertEquals(Thread.State.WAITING, readerThread.get().getState());
        CompletableFuture.runAsync(subscription::close).get(2, TimeUnit.SECONDS);
        assertTrue(readFailure.get(2, TimeUnit.SECONDS).getMessage() != null);
        reader.join();
      }
      peerDone.get(2, TimeUnit.SECONDS);
    }
  }

  private static AgentTurnOpen readOpen(byte[] bytes) throws IOException {
    return AgentTurnOpen.parseFrom(bytes);
  }

  private static AgentTurnAck readAck(MuxStream stream) throws IOException {
    int length = new DataInputStream(stream.input()).readInt();
    byte[] bytes = stream.input().readNBytes(length);
    if (bytes.length != length) {
      throw new IOException("truncated ACK");
    }
    return AgentTurnAck.parseFrom(bytes);
  }

  private static void writeMessage(MuxStream stream, byte[] bytes) throws IOException {
    stream.output().write(ByteBuffer.allocate(4).putInt(bytes.length).array());
    stream.output().write(bytes);
    stream.output().flush();
  }

  private static MuxTransport carrier(Socket socket) throws IOException {
    InputStream in = socket.getInputStream();
    OutputStream out = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return in;
      }

      @Override
      public OutputStream output() {
        return out;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
