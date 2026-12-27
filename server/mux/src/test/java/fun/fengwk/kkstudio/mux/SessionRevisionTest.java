package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.EMPTY;
import static fun.fengwk.kkstudio.mux.Frame.Type.*;
import static fun.fengwk.kkstudio.mux.MuxException.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import fun.fengwk.kkstudio.mux.SessionWireTest.GateTransport;
import fun.fengwk.kkstudio.mux.SessionWireTest.RawPeer;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/** Wire ordering checks with a deliberately stalled writer. */
@Timeout(value = 10, threadMode = ThreadMode.SEPARATE_THREAD)
class SessionRevisionTest {
  @Test
  void queuedOpenGetsIdOnlyWhenWrittenAndCanceledOpenConsumesNoId() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      blockOnFirstAck(gated, session, peer);
      for (String invalid : new String[] {"", "Events", "x y", "a".repeat(33), "é"}) {
        assertThrows(IllegalArgumentException.class, () -> session.open(invalid, 1, EMPTY));
      }
      MuxStream canceled = session.open("events", 1, EMPTY);
      assertEquals(0, canceled.id());
      canceled.reset(CANCEL, "not needed");

      MuxStream first = session.open("a".repeat(29) + "-90", 1, EMPTY);
      MuxStream second = session.open("events", 1, EMPTY);
      assertEquals(0, first.id());
      assertEquals(0, second.id());
      first.output().write(7);
      first.output().close();
      second.output().close();
      gated.release();
      assertEquals(OPEN_ACK, peer.read().type());
      assertFrame(peer, OPEN, 1);
      assertFrame(peer, OPEN, 3);
      assertEquals(1, first.id());
      assertEquals(3, second.id());
      assertFrame(peer, FIN, 3);
      assertArrayEquals(new byte[] {7}, assertFrame(peer, DATA, 1).payload());
      assertFrame(peer, FIN, 1);

      int unknownCode = 0xf1234567;
      peer.send(Frame.control(RST, 1, ByteBuffer.allocate(4).putInt(unknownCode).array()));
      assertEquals(
          unknownCode, assertThrows(MuxException.class, first::awaitAcknowledgment).code());
    }
  }

  @Test
  void rejectsFrameReferencingQueuedUnassignedLocalId() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      blockOnFirstAck(gated, session, peer);
      MuxStream queued = session.open("events", 1, EMPTY);
      assertEquals(0, queued.id());
      peer.send(Frame.control(OPEN_ACK, 1, EMPTY));
      assertEquals(
          PROTOCOL_ERROR, assertThrows(MuxException.class, queued::awaitAcknowledgment).code());
      gated.release();
      assertFrame(peer, OPEN_ACK, 2);
      assertEquals(PROTOCOL_ERROR, assertFrame(peer, GOAWAY, 0).intAt(4));
    }
  }

  @Test
  void goAwayDropsQueuedAckAndLocalOpenButIncludesAckAlreadyWriting() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      blockOnFirstAck(gated, session, peer);
      MuxStream local = session.open("events", 1, EMPTY);
      peer.send(open(4));
      MuxStream queued = session.accept();
      queued.acknowledge(EMPTY);
      queued.output().close(); // Neither this FIN nor the queued ACK may precede the refusal.
      session.goAway(NO_ERROR, "draining");
      assertEquals(
          REFUSED_STREAM, assertThrows(MuxException.class, local::awaitAcknowledgment).code());

      gated.release();
      assertFrame(peer, OPEN_ACK, 2);
      assertEquals(2, assertFrame(peer, GOAWAY, 0).intAt(0));
      assertEquals(REFUSED_STREAM, assertFrame(peer, RST, 4).intAt(0));
    }
  }

  @Test
  void localStreamLimitIncludesPendingOpens() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      blockOnFirstAck(gated, session, peer);
      MuxStream first = session.open("events", 1, EMPTY);
      for (int i = 1; i < MuxSession.MAX_STREAMS; i++) {
        assertEquals(0, session.open("events", 1, EMPTY).id());
      }
      assertEquals(
          TOO_MANY_STREAMS,
          assertThrows(MuxException.class, () -> session.open("events", 1, EMPTY)).code());
      first.close();
      assertEquals(0, session.open("events", 1, EMPTY).id());
    }
  }

  @Test
  void coalescesCreditPerTargetWhileWriterIsBlocked() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      peer.send(open(2));
      MuxStream stream = session.accept();
      gated.blockNextWrite();
      stream.acknowledge(EMPTY);
      gated.awaitBlocked();
      // Connection credit accrues on receipt; stream credit accrues on each application read.
      for (int i = 0; i < 2; i++) {
        peer.send(new Frame(DATA, 0, 1, 2, new byte[1000]));
      }
      for (int i = 0; i < 2000; i++) {
        assertEquals(0, stream.input().read());
      }
      peer.send(Frame.control(PING, 0, new byte[8]));
      gated.release();
      assertFrame(peer, OPEN_ACK, 2);
      assertEquals(2000, assertFrame(peer, WINDOW_UPDATE, 0).intAt(0));
      assertEquals(2000, assertFrame(peer, WINDOW_UPDATE, 2).intAt(0));
      assertEquals(1, assertFrame(peer, PING, 0).flags());
    }
  }

  @Test
  void slowConsumerDoesNotBlockOtherStreamsAndResetCancelsPendingWrites() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(pair[0], true)) {
      MuxStream slow = session.open("slow", 0, EMPTY);
      assertFrame(peer, OPEN, 1);
      for (int left = MuxSession.STREAM_WINDOW; left > 0; left -= Frame.MAX_DATA) {
        int size = Math.min(left, Frame.MAX_DATA);
        slow.output().write(new byte[size]);
        assertEquals(size, assertFrame(peer, DATA, 1).payload().length);
      }
      // No stream credit remains. One chunk queues; the next write must wait.
      slow.output().write(1);
      CountDownLatch writing = new CountDownLatch(1);
      FutureTask<MuxException> writer =
          new FutureTask<>(
              () -> {
                writing.countDown();
                return assertThrows(MuxException.class, () -> slow.output().write(2));
              });
      Thread.startVirtualThread(writer);
      writing.await();
      MuxStream fast = session.open("fast", 1, EMPTY);
      assertFrame(peer, OPEN, 3);
      fast.output().write(3);
      assertArrayEquals(new byte[] {3}, assertFrame(peer, DATA, 3).payload());
      assertFalse(writer.isDone());
      peer.send(Frame.control(RST, 1, ByteBuffer.allocate(4).putInt(CANCEL).array()));
      assertEquals(CANCEL, writer.get().code());
      peer.send(Frame.control(WINDOW_UPDATE, 1, ByteBuffer.allocate(4).putInt(1).array()));
      peer.send(Frame.control(PING, 0, new byte[8]));
      assertFrame(peer, PING, 0);
      fast.output().write(4);
      assertArrayEquals(new byte[] {4}, assertFrame(peer, DATA, 3).payload());
    }
  }

  @Test
  void slicesQueuedDataToRemainingConnectionWindow() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    GateTransport gated = new GateTransport(pair[0]);
    try (RawPeer peer = new RawPeer(pair[1]);
        MuxSession session = MuxSession.plaintext(gated, true)) {
      int remaining = MuxSession.CONNECTION_WINDOW - 100;
      while (remaining > 0) {
        MuxStream filler = session.open("filler", 1, EMPTY);
        int id = peer.read().streamId();
        int window = Math.min(remaining, MuxSession.STREAM_WINDOW);
        remaining -= window;
        while (window > 0) {
          int size = Math.min(window, Frame.MAX_DATA);
          filler.output().write(new byte[size]);
          assertEquals(size, assertFrame(peer, DATA, id).payload().length);
          window -= size;
        }
      }
      MuxStream first = session.open("first", 1, EMPTY);
      int firstId = peer.read().streamId();
      MuxStream second = session.open("second", 1, EMPTY);
      int secondId = peer.read().streamId();

      // Both writes queue against the same 100 bytes of available connection credit.
      gated.blockNextWrite();
      peer.send(Frame.control(PING, 0, new byte[8]));
      gated.awaitBlocked();
      first.output().write(new byte[80]);
      byte[] payload = new byte[80];
      payload[19] = 1;
      payload[20] = 2;
      second.output().write(payload);
      second.output().close();
      gated.release();
      assertFrame(peer, PING, 0);
      assertEquals(80, assertFrame(peer, DATA, firstId).payload().length);
      byte[] prefix = assertFrame(peer, DATA, secondId).payload();
      assertEquals(20, prefix.length);
      assertEquals(1, prefix[19]);
      peer.send(Frame.control(WINDOW_UPDATE, 0, ByteBuffer.allocate(4).putInt(60).array()));
      byte[] suffix = assertFrame(peer, DATA, secondId).payload();
      assertEquals(60, suffix.length);
      assertEquals(2, suffix[0]);
      assertFrame(peer, FIN, secondId);
    }
  }

  private static void blockOnFirstAck(GateTransport gated, MuxSession session, RawPeer peer)
      throws Exception {
    peer.send(open(2));
    MuxStream stream = session.accept();
    gated.blockNextWrite();
    stream.acknowledge(EMPTY);
    gated.awaitBlocked();
  }

  private static Frame open(int id) {
    return new Frame(OPEN, 0, 1, id, new byte[] {1, 'x'});
  }

  private static Frame assertFrame(RawPeer peer, Frame.Type type, int id) throws Exception {
    Frame frame = peer.read();
    assertEquals(type, frame.type());
    assertEquals(id, frame.streamId());
    return frame;
  }
}
