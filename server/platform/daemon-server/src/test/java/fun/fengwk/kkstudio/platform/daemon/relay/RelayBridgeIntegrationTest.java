package fun.fengwk.kkstudio.platform.daemon.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import fun.fengwk.kkstudio.mux.Frame;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.Daemon;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RelayBridgeIntegrationTest {
  private static final int STREAM_WINDOW = 262_144;
  private static final Daemon DAEMON =
      new Daemon(
          7001L, UUID.randomUUID(), UUID.randomUUID(), RelayTypes.encodePublicKey(new byte[32]));

  @Test
  void relaysOpaqueBytesAndSlowConsumerDoesNotBlockAnotherStream() throws Exception {
    try (RelayFixture fixture = new RelayFixture()) {
      RelayPath slow = fixture.openRelay();
      CompletableFuture<Void> slowWrite = new CompletableFuture<>();
      Thread.startVirtualThread(
          () -> {
            try {
              slow.browser().output().write(new byte[STREAM_WINDOW * 8]);
              slowWrite.complete(null);
            } catch (IOException closed) {
              slowWrite.completeExceptionally(closed);
            }
          });
      assertThrows(TimeoutException.class, () -> slowWrite.get(250, TimeUnit.MILLISECONDS));

      RelayPath fast = fixture.openRelay();
      byte[] payload = new byte[197_123];
      for (int i = 0; i < payload.length; i++) {
        payload[i] = (byte) (i * 31);
      }
      fast.browser().output().write(payload);
      byte[] received = fast.daemon().input().readNBytes(payload.length);
      assertArrayEquals(payload, received);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void closingEitherCarrierEndsTheRelayedStream(boolean closeBrowserCarrier) throws Exception {
    try (RelayFixture fixture = new RelayFixture()) {
      RelayPath path = fixture.openRelay();
      MuxStream observer = closeBrowserCarrier ? path.daemon() : path.browser();
      CompletableFuture<Integer> read =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return observer.input().read();
                } catch (IOException closed) {
                  throw new RuntimeException(closed);
                }
              });

      if (closeBrowserCarrier) {
        fixture.browser.client().close();
      } else {
        fixture.daemon.peer().close();
      }

      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            try {
              int result = read.get(5, TimeUnit.SECONDS);
              assertEquals(-1, result);
            } catch (ExecutionException closed) {
              // Mux resets report carrier teardown as an IOException on the opposite stream.
              assertInstanceOf(IOException.class, closed.getCause().getCause());
            }
          });
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void finishingOneDirectionKeepsItsUnreadTailAndTheOppositeDirection(boolean daemonFinishes)
      throws Exception {
    // 端到端连接排空后以 FIN 结束中继流；若转成 RST，对端尚未读取的最终回执会被丢弃，传输被误报为失败。
    try (RelayFixture fixture = new RelayFixture()) {
      RelayPath path = fixture.openRelay();
      MuxStream finishing = daemonFinishes ? path.daemon() : path.browser();
      MuxStream reading = daemonFinishes ? path.browser() : path.daemon();
      byte[] tail = new byte[STREAM_WINDOW / 2];
      Arrays.fill(tail, (byte) 7);
      finishing.output().write(tail);
      finishing.output().close();

      MuxPair receivingPair = daemonFinishes ? fixture.browser : fixture.daemon;
      assertEquals(reading.id(), receivingPair.firstFin().get(5, TimeUnit.SECONDS).longValue());
      reading.output().write(new byte[] {1, 2, 3});
      assertArrayEquals(new byte[] {1, 2, 3}, finishing.input().readNBytes(3));
      assertArrayEquals(tail, reading.input().readAllBytes());

      reading.output().close();
      assertEquals(-1, finishing.input().read());
      fixture.bridge.join(Duration.ofSeconds(5));
      assertFalse(fixture.bridge.isAlive());
    }
  }

  private record RelayPath(MuxStream browser, MuxStream daemon) {}

  private static final class RelayFixture implements AutoCloseable {
    private final MuxPair browser;
    private final MuxPair daemon;
    private final RelayConnections connections;
    private final Runnable unregister;
    private Thread bridge;

    RelayFixture() throws IOException {
      browser = MuxPair.open();
      daemon = MuxPair.open();
      connections = new RelayConnections();
      unregister = connections.register(DAEMON, daemon.client(), () -> true, ignored -> false);
    }

    RelayPath openRelay() throws IOException {
      byte[] parameters = {0, (byte) 0xff, 3};
      MuxStream browserSource = browser.client().open("relay", 1, parameters);
      MuxStream browserRelay = browser.peer().accept();
      browserRelay.acknowledge(new byte[0]);
      browserSource.awaitAcknowledgment();

      MuxStream daemonRelay = connections.openRelay(DAEMON);
      MuxStream daemonPeer = daemon.peer().accept();
      daemonPeer.acknowledge(new byte[0]);
      daemonRelay.awaitAcknowledgment();

      bridge = Thread.startVirtualThread(() -> RelayBridge.run(browserRelay, daemonRelay));
      return new RelayPath(browserSource, daemonPeer);
    }

    @Override
    public void close() {
      unregister.run();
      browser.close();
      daemon.close();
    }
  }

  private record MuxPair(MuxSession client, MuxSession peer, CompletableFuture<Long> firstFin)
      implements AutoCloseable {
    static MuxPair open() throws IOException {
      try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
        Socket clientSocket = new Socket("127.0.0.1", listener.getLocalPort());
        Socket peerSocket = listener.accept();
        var firstFin = new CompletableFuture<Long>();
        return new MuxPair(
            MuxSession.plaintext(carrier(clientSocket, firstFin), true),
            MuxSession.plaintext(carrier(peerSocket, firstFin), false),
            firstFin);
      }
    }

    @Override
    public void close() {
      client.close();
      peer.close();
    }
  }

  private static MuxTransport carrier(Socket socket, CompletableFuture<Long> firstFin)
      throws IOException {
    var input =
        new FilterInputStream(socket.getInputStream()) {
          private Long fin;

          @Override
          public byte[] readNBytes(int length) throws IOException {
            byte[] body = in.readNBytes(length);
            if (body.length == length) {
              Frame frame = Frame.decode(body);
              if (frame.type() == Frame.Type.FIN) {
                fin = Integer.toUnsignedLong(frame.streamId());
              }
            }
            return body;
          }

          @Override
          public int read() throws IOException {
            // Mux reads the next record header only after dispatching the previous frame.
            if (fin != null) {
              firstFin.complete(fin);
              fin = null;
            }
            return in.read();
          }
        };
    var output = socket.getOutputStream();
    return new MuxTransport() {
      @Override
      public InputStream input() {
        return input;
      }

      @Override
      public OutputStream output() {
        return output;
      }

      @Override
      public void close() throws IOException {
        socket.close();
      }
    };
  }
}
