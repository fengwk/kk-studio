package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.Type.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.KeyPairGenerator;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Session-level wire checks driven by a single raw, plaintext peer. */
@Timeout(value = 10, threadMode = ThreadMode.SEPARATE_THREAD)
class SessionWireTest {

  @Test
  void closingStreamAfterTerminalFailurePreservesOriginalMuxException() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, false)) {
      peer.send(open(1));
      MuxStream stream = session.accept();
      stream.acknowledge(new byte[0]);
      assertEquals(OPEN_ACK, peer.read().type());

      gated.blockNextWrite();
      peer.send(Frame.control(PING, 0, new byte[8]));
      gated.awaitBlocked();
      peer.send(open(2)); // The peer uses odd stream IDs; this starts terminal GOAWAY drain.

      MuxException failure =
          assertThrows(
              MuxException.class,
              () -> {
                try (stream) {
                  stream.input().read();
                }
              });
      assertEquals(MuxException.PROTOCOL_ERROR, failure.code());

      gated.release();
      assertEquals(PING, peer.read().type());
      assertGoAway(peer, MuxException.PROTOCOL_ERROR);
    }
  }

  @Test
  void rejectsWrongParityDuplicatesSkippedAndUnopenedIds() throws Exception {
    assertProtocolFailure(peer -> peer.send(open(2)), MuxException.PROTOCOL_ERROR);
    assertProtocolFailure(peer -> peer.send(open(3)), MuxException.PROTOCOL_ERROR);
    for (Frame invalid : new Frame[] {open(1), open(5), Frame.control(FIN, 3, new byte[0])}) {
      assertProtocolFailure(
          peer -> {
            peer.send(open(1));
            peer.send(invalid);
          },
          MuxException.PROTOCOL_ERROR);
    }
  }

  @Test
  void rejectsDataAndDuplicateFinAfterPeerFinOnActiveStream() throws Exception {
    Frame fin = Frame.control(FIN, 1, new byte[0]);
    for (Frame invalid : new Frame[] {fin, new Frame(DATA, 0, 1, 1, new byte[] {7})}) {
      assertProtocolFailure(
          peer -> {
            peer.send(open(1));
            peer.send(fin);
            peer.send(invalid);
          },
          MuxException.PROTOCOL_ERROR);
    }
  }

  @Test
  void rejectsWrongDirectionAndDuplicateOpenAck() throws Exception {
    assertProtocolFailure(
        peer -> {
          peer.send(open(1));
          peer.send(Frame.control(OPEN_ACK, 1, new byte[0]));
        },
        MuxException.PROTOCOL_ERROR);
    withPeer(
        (session, peer) -> {
          MuxStream stream = session.open("x", 1, new byte[0]);
          Frame request = peer.read();
          Frame ack = Frame.control(OPEN_ACK, request.streamId(), new byte[0]);
          peer.send(ack);
          stream.awaitAcknowledgment();
          peer.send(ack);
          assertGoAway(peer, MuxException.PROTOCOL_ERROR);
        });
  }

  @Test
  void enforcesRemoteStreamLimitAndReleasesOnBothFins() throws Exception {
    withPeer(
        (session, peer) -> {
          MuxStream first = null;
          for (int id = 1; id <= 257; id += 2) {
            peer.send(open(id));
            if (id < 257) {
              MuxStream opened = session.accept();
              if (first == null) {
                first = opened;
              }
            }
          }
          Frame refused = peer.read();
          assertEquals(RST, refused.type());
          assertEquals(257, refused.streamId());
          assertEquals(MuxException.TOO_MANY_STREAMS, refused.intAt(0));

          first.acknowledge(new byte[0]);
          assertEquals(OPEN_ACK, peer.read().type());
          first.output().close();
          assertEquals(FIN, peer.read().type());
          peer.send(open(259));
          assertEquals(MuxException.TOO_MANY_STREAMS, peer.read().intAt(0));
          peer.send(Frame.control(FIN, 1, new byte[0]));
          peer.send(open(261));
          assertEquals(261, session.accept().id());
        });
  }

  @Test
  void resetPreservesQueuedBatchCreditAndLateDataReturnsItExactlyOnce() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (MuxSession session = MuxSession.plaintext(gated, false);
        RawPeer peer = new RawPeer(pair[1])) {
      peer.send(open(1, 2));
      MuxStream stream = session.accept();
      stream.acknowledge(new byte[0]);
      assertEquals(OPEN_ACK, peer.read().type());
      peer.send(open(3));
      assertEquals(3, session.accept().id());
      gated.blockNextWrite();
      peer.send(new Frame(PING, 0, 0, 0, new byte[8]));
      gated.awaitBlocked();
      peer.send(new Frame(DATA, 0, 2, 1, new byte[5]));
      peer.send(new Frame(DATA, 0, 1, 3, new byte[7]));
      peer.send(Frame.control(RST, 1, reason(MuxException.CANCEL)));
      peer.send(Frame.control(FIN, 1, new byte[0])); // Closed streams ignore non-DATA.
      peer.send(new Frame(DATA, 0, 2, 1, new byte[3]));
      peer.send(new Frame(PING, 0, 0, 0, new byte[8]));
      peer.send(open(5));
      assertEquals(5, session.accept().id()); // All preceding frames have been processed.
      gated.release();
      assertEquals(PING, peer.read().type());
      assertCredit(peer.read(), 0, 1, 8);
      assertCredit(peer.read(), 0, 0, 7);
      assertEquals(PING, peer.read().type());
    }
  }

  @Test
  void returnsConnectionCreditOnBufferingAndStreamCreditOnApplicationRead() throws Exception {
    withPeer(
        (session, peer) -> {
          peer.send(open(1, 2));
          MuxStream stream = session.accept();
          stream.acknowledge(new byte[0]);
          assertEquals(OPEN_ACK, peer.read().type());
          peer.send(new Frame(DATA, 0, 2, 1, new byte[] {4, 5, 6}));
          assertCredit(peer.read(), 0, 1, 3);
          byte[] received = new byte[3];
          assertEquals(3, stream.input().read(received));
          assertArrayEquals(new byte[] {4, 5, 6}, received);
          assertCredit(peer.read(), 1, 0, 3);
        });
  }

  @Test
  void rejectsConnectionAndStreamWindowUpdateOverflow() throws Exception {
    withPeer(
        (session, peer) -> {
          peer.send(open(1));
          for (int id : new int[] {0, 1}) {
            int initial = id == 0 ? MuxSession.CONNECTION_WINDOW : MuxSession.STREAM_WINDOW;
            peer.send(windowUpdate(id, Integer.MAX_VALUE - initial));
          }
          peer.send(open(3));
          assertEquals(1, session.accept().id());
          assertEquals(3, session.accept().id()); // Both windows reached the exact legal maximum.
          peer.send(windowUpdate(1, 1));
          assertGoAway(peer, MuxException.FLOW_CONTROL_ERROR);
        });
    assertProtocolFailure(
        peer -> peer.send(windowUpdate(0, Integer.MAX_VALUE)), MuxException.FLOW_CONTROL_ERROR);
  }

  @Test
  void rejectsBatchCreditOverflowAndInvalidFlagScope() throws Exception {
    assertProtocolFailure(
        peer -> peer.send(new Frame(WINDOW_UPDATE, 1, 0, 0, reason(1))),
        MuxException.FLOW_CONTROL_ERROR);
    for (Frame valid : new Frame[] {windowUpdate(1, 1), windowUpdate(0, 1), open(1)}) {
      byte[] wire = valid.encode();
      wire[2] = (byte) (valid.type() == WINDOW_UPDATE && valid.streamId() == 0 ? 2 : 1);
      assertProtocolFailure(
          peer -> Records.write(peer.carrier.output(), wire), MuxException.PROTOCOL_ERROR);
    }
  }

  @Test
  void rejectsStreamReceiveWindowOverflow() throws Exception {
    withPeer(
        (session, peer) -> {
          peer.send(open(1));
          MuxStream stream = session.accept();
          stream.acknowledge(new byte[0]);
          assertEquals(OPEN_ACK, peer.read().type());
          byte[] chunk = new byte[Frame.MAX_DATA];
          for (int i = 0; i < 17; i++) {
            peer.send(new Frame(DATA, 0, 1, 1, chunk));
          }
          assertGoAway(peer, MuxException.FLOW_CONTROL_ERROR);
        });
  }

  @Test
  void sendsKeepaliveAtFifteenSecondsAndTimesOutAtFortyFive() throws Exception {
    AtomicLong now = new AtomicLong();
    withPeer(
        (session, peer) -> {
          now.set(TimeUnit.SECONDS.toNanos(15));
          session.tick();
          Frame ping = peer.read();
          assertEquals(PING, ping.type());
          assertEquals(0, ping.flags());
          now.set(TimeUnit.SECONDS.toNanos(45));
          session.tick();
          assertNull(Records.read(peer.carrier.input()));
          assertEquals(
              MuxException.TIMEOUT, assertThrows(MuxException.class, session::accept).code());
        },
        now::get);
  }

  @Test
  void inboundFrameRestartsIdlePeriodWithoutAnOutboundResponse() throws Exception {
    AtomicLong now = new AtomicLong();
    withPeer(
        (session, peer) -> {
          now.set(TimeUnit.SECONDS.toNanos(10));
          peer.send(open(1));
          assertEquals(1, session.accept().id()); // OPEN was read, but no ACK has been sent.
          now.set(TimeUnit.SECONDS.toNanos(15));
          session.tick();
          peer.carrier.setReadTimeout(200);
          assertThrows(SocketTimeoutException.class, peer::read);
          peer.carrier.setReadTimeout(5000);
          now.set(TimeUnit.SECONDS.toNanos(25));
          session.tick();
          assertEquals(PING, peer.read().type());
        },
        now::get);
  }

  @Test
  void goAwayCarriesAcceptedCutoffAndDrainsAtThirtySeconds() throws Exception {
    AtomicLong now = new AtomicLong();
    withPeer(
        (session, peer) -> {
          peer.send(open(1));
          MuxStream accepted = session.accept();
          accepted.acknowledge(new byte[0]);
          assertEquals(OPEN_ACK, peer.read().type());
          session.goAway(MuxException.NO_ERROR, "drain");
          Frame goAway = peer.read();
          assertEquals(GOAWAY, goAway.type());
          assertEquals(1, goAway.intAt(0));
          peer.send(open(3));
          Frame refused = peer.read();
          assertEquals(RST, refused.type());
          assertEquals(MuxException.REFUSED_STREAM, refused.intAt(0));
          now.set(TimeUnit.SECONDS.toNanos(30));
          session.tick();
          assertEquals(
              MuxException.TIMEOUT, assertThrows(MuxException.class, session::accept).code());
          assertNull(Records.read(peer.carrier.input()));
        },
        now::get);
  }

  @Test
  void givesControlFramesPriorityOverQueuedData() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    MuxSession session = new MuxSession(gated, false, null, null, null, System::nanoTime, false);
    RawPeer peer = new RawPeer(pair[1]);
    try {
      peer.send(new Frame(OPEN, 0, 2, 1, new byte[] {1, 'x'}));
      MuxStream bulk = session.accept();
      gated.blockNextWrite();
      bulk.acknowledge(new byte[0]);
      gated.awaitBlocked();
      bulk.output().write(1);
      peer.send(open(3));
      MuxStream first = session.accept();
      first.acknowledge(new byte[0]);
      first.output().write(3);
      peer.send(open(5));
      MuxStream second = session.accept();
      second.acknowledge(new byte[0]);
      second.output().write(5);
      byte[] token = ByteBuffer.allocate(8).putLong(42).array();
      peer.send(new Frame(PING, 0, 0, 0, token));
      peer.send(open(7));
      assertEquals(7, session.accept().id()); // The reader has queued the PING reply.
      gated.release();
      for (int i = 0; i < 3; i++) {
        assertEquals(OPEN_ACK, peer.read().type());
      }
      Frame ping = peer.read();
      assertEquals(PING, ping.type());
      assertEquals(1, ping.flags());
      assertArrayEquals(token, ping.payload());
      for (int id : new int[] {3, 5, 1}) {
        Frame frame = peer.read();
        assertEquals(DATA, frame.type());
        assertEquals(id, frame.streamId());
      }
    } finally {
      gated.release();
      session.close();
      peer.close();
    }
  }

  @Test
  void dispatchesByteQuantaAndRotatesAnUnfinishedStreamBehindItsTierPeers() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (MuxSession session = MuxSession.plaintext(gated, false);
        RawPeer peer = new RawPeer(pair[1])) {
      gated.blockNextWrite();
      peer.send(new Frame(PING, 0, 0, 0, new byte[8]));
      gated.awaitBlocked();
      byte[] chunk = new byte[Frame.MAX_DATA];
      for (int id = 1; id <= 33; id += 2) {
        peer.send(open(id, id <= 19 ? 0 : id <= 29 ? 1 : 2));
        MuxStream stream = session.accept();
        stream.acknowledge(new byte[0]);
        if (id == 1) {
          stream.output().write(1);
        } else {
          stream.output().write(chunk);
        }
        if (id == 17) {
          stream.output().close();
        }
      }
      gated.release();
      assertEquals(PING, peer.read().type());
      for (int id = 1; id <= 33; id += 2) {
        Frame ack = peer.read();
        assertEquals(OPEN_ACK, ack.type());
        assertEquals(id, ack.streamId());
      }
      assertData(peer.read(), 1, 1);
      for (int id = 3; id <= 15; id += 2) {
        assertData(peer.read(), id, chunk.length);
      }
      assertData(peer.read(), 17, chunk.length - 1);
      for (int id = 21; id <= 27; id += 2) {
        assertData(peer.read(), id, chunk.length);
      }
      assertData(peer.read(), 31, chunk.length);
      assertData(peer.read(), 19, chunk.length);
      assertData(peer.read(), 17, 1);
      Frame fin = peer.read();
      assertEquals(FIN, fin.type());
      assertEquals(17, fin.streamId());
      assertData(peer.read(), 29, chunk.length);
      assertData(peer.read(), 33, chunk.length);
    }
  }

  @Test
  void batchLimitIsSharedAndResetDoesNotRefundInFlightBytes() throws Exception {
    withPeer(
        (session, peer) -> {
          MuxStream first = acceptAndAck(session, peer, 1, 2);
          MuxStream second = acceptAndAck(session, peer, 3, 2);
          MuxStream interactive = acceptAndAck(session, peer, 5, 1);
          byte[] chunk = new byte[Frame.MAX_DATA];
          for (int i = 0; i < 16; i++) {
            first.output().write(chunk);
            assertData(peer.read(), 1, chunk.length);
          }
          first.reset(MuxException.CANCEL, "");
          assertEquals(RST, peer.read().type());
          peer.send(windowUpdate(0, 2));
          peer.send(open(7));
          assertEquals(7, session.accept().id());
          second.output().write(new byte[2]);
          interactive.output().write(42);
          assertData(peer.read(), 5, 1);
          peer.send(new Frame(WINDOW_UPDATE, 1, 0, 0, reason(1)));
          assertData(peer.read(), 3, 1);
          peer.send(new Frame(WINDOW_UPDATE, 1, 0, 0, reason(1)));
          assertData(peer.read(), 3, 1);
        });
  }

  @Test
  void closesWhenControlQueueOverflowsBehindBlockedWriter() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    MuxSession session = new MuxSession(gated, false, null, null, null, System::nanoTime, false);
    RawPeer peer = new RawPeer(pair[1]);
    try {
      gated.blockNextWrite();
      peer.send(new Frame(PING, 0, 0, 0, new byte[8]));
      gated.awaitBlocked();
      for (int i = 0; i < 1025; i++) {
        peer.send(new Frame(PING, 0, 0, 0, ByteBuffer.allocate(8).putLong(i).array()));
      }
      assertThrows(IOException.class, session::accept);
    } finally {
      gated.release();
      session.close();
      peer.close();
    }
  }

  @Test
  void connectionAndBatchWindowsCannotBeExceededWhileCreditsAreQueued() throws Exception {
    assertReceiveWindowLimit(1, MuxSession.CONNECTION_WINDOW);
    assertReceiveWindowLimit(2, 256 * 1024);
  }

  private static void assertReceiveWindowLimit(int priority, int limit) throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (MuxSession session = MuxSession.plaintext(gated, false);
        RawPeer peer = new RawPeer(pair[1])) {
      gated.blockNextWrite();
      peer.send(new Frame(PING, 0, 0, 0, new byte[8]));
      gated.awaitBlocked();
      byte[] chunk = new byte[Frame.MAX_DATA];
      int overflowId = 1 + 2 * (limit / MuxSession.STREAM_WINDOW);
      for (int id = 1; id <= overflowId; id += 2) {
        peer.send(open(id, priority));
        assertEquals(id, session.accept().id());
        int chunks = id < overflowId ? MuxSession.STREAM_WINDOW / chunk.length : 1;
        for (int i = 0; i < chunks; i++) {
          peer.send(new Frame(DATA, 0, priority, id, chunk));
        }
      }
      // Each stream fits its own window, but their total exceeds the shared window.
      assertEquals(
          MuxException.FLOW_CONTROL_ERROR,
          assertThrows(MuxException.class, session::accept).code());
      gated.release();
      assertEquals(PING, peer.read().type());
      assertGoAway(peer, MuxException.FLOW_CONTROL_ERROR);
    }
  }

  @Test
  void stalledAuthAckWriteDoesNotExtendAuthenticationDeadline() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    var keys = KeyPairGenerator.getInstance("X25519");
    var serverKey = keys.generateKeyPair().getPrivate();
    AtomicLong now = new AtomicLong();
    try (MuxSession server = new MuxSession(gated, false, serverKey, null, null, now::get, false);
        MuxSession client =
            MuxSession.initiateNoise(
                pair[1],
                keys.generateKeyPair().getPrivate(),
                MuxSession.noisePublicKey(serverKey),
                new byte[0])) {
      server.awaitAuthentication();
      gated.blockNextWrite();
      server.authenticate(new byte[0]);
      gated.awaitBlocked();
      now.set(TimeUnit.SECONDS.toNanos(10));
      server.tick();
      assertEquals(
          MuxException.TIMEOUT, assertThrows(MuxException.class, server::awaitReady).code());
      assertThrows(IOException.class, client::awaitReady);
    }
  }

  @Test
  void rejectsGoAwayCutoffsThatAreNotAllocatedOrThatIncrease() throws Exception {
    for (int cutoff : new int[] {1, 6, 4}) {
      withPeer(
          (session, peer) -> {
            session.open("first", 1, new byte[0]);
            assertEquals(2, peer.read().streamId());
            session.open("second", 1, new byte[0]);
            assertEquals(4, peer.read().streamId());
            if (cutoff == 4) {
              // A later GOAWAY cannot re-admit the second stream.
              peer.send(goAway(2));
            }
            peer.send(goAway(cutoff));
            assertGoAway(peer, MuxException.PROTOCOL_ERROR);
          });
    }
  }

  private static Frame goAway(int cutoff) {
    return Frame.control(GOAWAY, 0, ByteBuffer.allocate(8).putInt(cutoff).array());
  }

  private static void assertProtocolFailure(SendAction action, int code) throws Exception {
    withPeer(
        (session, peer) -> {
          action.run(peer);
          assertGoAway(peer, code);
        });
  }

  private static void withPeer(PeerAction action) throws Exception {
    withPeer(action, System::nanoTime);
  }

  private static void withPeer(PeerAction action, LongSupplier clock) throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    MuxSession session = new MuxSession(pair[0], false, null, null, null, clock, false);
    RawPeer peer = new RawPeer(pair[1]);
    try {
      action.run(session, peer);
    } finally {
      session.close();
      peer.close();
    }
  }

  private static MuxStream acceptAndAck(MuxSession session, RawPeer peer, int id, int priority)
      throws IOException {
    peer.send(open(id, priority));
    MuxStream stream = session.accept();
    stream.acknowledge(new byte[0]);
    assertEquals(OPEN_ACK, peer.read().type());
    return stream;
  }

  private static Frame open(int id) {
    return open(id, 1);
  }

  private static Frame open(int id, int priority) {
    return new Frame(OPEN, 0, priority, id, new byte[] {1, 'x'});
  }

  private static void assertCredit(Frame frame, int id, int flags, int amount) {
    assertEquals(WINDOW_UPDATE, frame.type());
    assertEquals(id, frame.streamId());
    assertEquals(flags, frame.flags());
    assertEquals(amount, frame.intAt(0));
  }

  private static void assertData(Frame frame, int id, int length) {
    assertEquals(DATA, frame.type());
    assertEquals(id, frame.streamId());
    assertEquals(length, frame.body().length);
  }

  private static Frame windowUpdate(int id, int increment) {
    return Frame.control(WINDOW_UPDATE, id, ByteBuffer.allocate(4).putInt(increment).array());
  }

  private static byte[] reason(int code) {
    return ByteBuffer.allocate(4).putInt(code).array();
  }

  private static void assertGoAway(RawPeer peer, int code) throws IOException {
    Frame frame = peer.read();
    while (frame.type() == WINDOW_UPDATE) {
      frame = peer.read();
    }
    assertEquals(GOAWAY, frame.type());
    assertEquals(code, frame.intAt(4));
  }

  @FunctionalInterface
  private interface PeerAction {
    void run(MuxSession session, RawPeer peer) throws Exception;
  }

  @FunctionalInterface
  private interface SendAction {
    void run(RawPeer peer) throws Exception;
  }

  static final class RawPeer implements AutoCloseable {
    private final TestCarrier carrier;

    RawPeer(TestCarrier carrier) {
      this.carrier = carrier;
    }

    void send(Frame frame) throws IOException {
      Records.write(carrier.output(), frame.encode());
    }

    Frame read() throws IOException {
      return Frame.decode(Records.read(carrier.input()));
    }

    @Override
    public void close() throws IOException {
      carrier.close();
    }
  }

  static final class GateTransport implements MuxTransport {
    private final MuxTransport delegate;
    private volatile CountDownLatch entered = new CountDownLatch(0);
    private volatile CountDownLatch release = new CountDownLatch(0);
    private volatile boolean block;

    GateTransport(MuxTransport delegate) {
      this.delegate = delegate;
    }

    void blockNextWrite() {
      entered = new CountDownLatch(1);
      release = new CountDownLatch(1);
      block = true;
    }

    void awaitBlocked() throws InterruptedException {
      if (!entered.await(3, TimeUnit.SECONDS)) {
        throw new AssertionError("Writer did not reach gate");
      }
    }

    void release() {
      block = false;
      release.countDown();
    }

    @Override
    public InputStream input() {
      return delegate.input();
    }

    @Override
    public OutputStream output() {
      return new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          write(new byte[] {(byte) value});
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          if (block) {
            block = false;
            entered.countDown();
            try {
              if (!release.await(3, TimeUnit.SECONDS)) {
                throw new IOException("Writer gate timed out");
              }
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
              throw new IOException(e);
            }
          }
          delegate.output().write(bytes, offset, length);
        }

        @Override
        public void flush() throws IOException {
          delegate.output().flush();
        }
      };
    }

    @Override
    public void close() throws IOException {
      try {
        delegate.close();
      } finally {
        release();
      }
    }
  }
}
