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
          REFUSED_STREAM,
          assertThrows(MuxException.class, () -> session.open("events", 1, EMPTY)).code());
      first.close();
      assertEquals(0, session.open("events", 1, EMPTY).id());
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
