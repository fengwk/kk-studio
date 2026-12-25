package fun.fengwk.kkstudio.mux;

import static fun.fengwk.kkstudio.mux.Frame.EMPTY;
import static fun.fengwk.kkstudio.mux.Frame.Type.*;
import static fun.fengwk.kkstudio.mux.MuxException.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Random;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionTest {
  @Test
  void unavailableErrorCodeUsesWireValueEleven() {
    assertEquals(11, UNAVAILABLE);
  }

  @Test
  void streamsUseBothParitiesAndCanSendBeforeAcceptanceAndAfterPeerFin() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    try (MuxSession client = MuxSession.plaintext(pipe[0], true);
        MuxSession server = MuxSession.plaintext(pipe[1], false)) {
      assertArrayEquals(EMPTY, client.awaitReady());
      MuxStream outgoing = client.open("events", 1, bytes("params"));
      outgoing.output().write(200);
      outgoing.output().close();
      outgoing.output().close();
      MuxStream incoming = server.accept();
      assertEquals(1, outgoing.id());
      assertEquals("events", incoming.name());
      assertArrayEquals(bytes("params"), incoming.parameters());
      assertThrows(IllegalStateException.class, () -> incoming.output().write(1));
      assertEquals(200, incoming.input().read()); // Optimistic DATA arrived without an OPEN_ACK.
      assertEquals(-1, incoming.input().read());
      incoming.acknowledge(bytes("ack"));
      assertArrayEquals(bytes("ack"), outgoing.awaitAcknowledgment());
      incoming.output().write(bytes("reply"));
      incoming.output().close();
      assertArrayEquals(bytes("reply"), outgoing.input().readAllBytes());

      MuxStream reverse = server.open("control", 0, EMPTY);
      MuxStream other = client.accept();
      assertEquals(2, reverse.id());
      other.reset(UNSUPPORTED_STREAM_TYPE, "unsupported");
      MuxException refused = assertThrows(MuxException.class, reverse::awaitAcknowledgment);
      assertEquals(UNSUPPORTED_STREAM_TYPE, refused.code());
      assertEquals("unsupported", refused.getMessage());
      client.open("events", 1, EMPTY);
      assertEquals(3, server.accept().id());
    }
  }

  @Test
  void goAwayRefusesUnprocessedStreamButKeepsAcceptedStreamOpenUntilBothFin() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    try (MuxSession client = MuxSession.plaintext(pipe[0], true);
        MuxSession server = MuxSession.plaintext(pipe[1], false)) {
      MuxStream accepted = client.open("events", 1, EMPTY);
      MuxStream remote = server.accept();
      remote.acknowledge(EMPTY);
      accepted.awaitAcknowledgment();
      MuxStream refused = client.open("events", 1, EMPTY);
      server.accept();
      server.goAway(NO_ERROR, "done");
      server.goAway(NO_ERROR, "already draining");
      assertEquals(
          REFUSED_STREAM, assertThrows(MuxException.class, refused::awaitAcknowledgment).code());
      assertEquals(
          REFUSED_STREAM,
          assertThrows(MuxException.class, () -> client.open("events", 1, EMPTY)).code());
      assertEquals(REFUSED_STREAM, assertThrows(MuxException.class, server::accept).code());
      accepted.output().write(42);
      accepted.output().close();
      assertEquals(42, remote.input().read());
      assertEquals(-1, remote.input().read());
      remote.output().close();
      assertEquals(-1, accepted.input().read());
      // The receiver's accept loop ends at carrier close, not at receipt of GOAWAY.
      MuxException closed = assertThrows(MuxException.class, client::accept);
      assertEquals(NO_ERROR, closed.code());
      assertEquals("done", closed.getMessage());
    }
  }

  @Test
  void onlyFinMakesAStreamCompleteWhenThePeerEndsItsCarrier() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    try (MuxSession client = MuxSession.plaintext(pipe[0], true);
        MuxSession server = MuxSession.plaintext(pipe[1], false)) {
      MuxStream finished = client.open("file", 2, EMPTY);
      MuxStream received = server.accept();
      received.acknowledge(EMPTY);
      MuxStream unfinished = client.open("file", 2, EMPTY);
      MuxStream truncated = server.accept();
      truncated.acknowledge(EMPTY);
      finished.output().write(bytes("whole"));
      finished.output().close();
      received.output().close();
      assertEquals(-1, finished.input().read());
      unfinished.output().write(bytes("partial"));
      // The FIN of the first stream is sent before this data, so both have arrived.
      assertEquals('p', truncated.input().read());

      pipe[0].endOutput();

      assertThrows(IOException.class, server::accept);
      assertArrayEquals(bytes("whole"), received.input().readAllBytes());
      assertThrows(IOException.class, () -> truncated.input().readAllBytes());
    }
  }

  @Test
  void relayCarriesFullNoiseConnectionAndIndependentFlowControl() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    PrivateKey clientKey = privateKey();
    PrivateKey serverKey = privateKey();
    try (MuxSession outerClient = MuxSession.plaintext(pipe[0], true);
        MuxSession outerServer = MuxSession.plaintext(pipe[1], false)) {
      MuxStream relayClient = outerClient.open("relay", 1, EMPTY);
      MuxStream relayServer = outerServer.accept();
      relayServer.acknowledge(EMPTY);
      try (MuxSession client =
              MuxSession.initiateNoise(
                  relayClient, clientKey, NoiseIk.publicKey(serverKey), bytes("ticket"));
          MuxSession server = MuxSession.respondNoise(relayServer, serverKey)) {
        MuxSession.AuthRequest request = server.awaitAuthentication();
        assertArrayEquals(NoiseIk.publicKey(clientKey), request.peerStatic());
        assertArrayEquals(bytes("ticket"), request.payload());
        assertThrows(IllegalStateException.class, () -> client.open("file", 2, EMPTY));
        assertThrows(IllegalStateException.class, () -> server.open("control", 0, EMPTY));
        server.authenticate(bytes("verified"));
        assertArrayEquals(bytes("verified"), client.awaitReady());
        server.awaitReady();
        MuxStream file = client.open("file", 2, EMPTY);
        MuxStream incoming = server.accept();
        incoming.acknowledge(EMPTY);
        file.awaitAcknowledgment();
        byte[] data = new byte[MuxSession.STREAM_WINDOW + 17];
        new Random(1L).nextBytes(data);
        FutureTask<Void> transfer =
            new FutureTask<>(
                () -> {
                  file.output().write(data);
                  file.output().close();
                  return null;
                });
        Thread.startVirtualThread(transfer);
        assertArrayEquals(data, incoming.input().readAllBytes());
        transfer.get(5, TimeUnit.SECONDS);
        incoming.output().close();
        assertEquals(-1, file.input().read());
      }
    }
  }

  @Test
  void noiseAuthAckRespectsCiphertextRecordLimit() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    PrivateKey serverKey = privateKey();
    try (MuxSession client =
            MuxSession.initiateNoise(pipe[0], privateKey(), NoiseIk.publicKey(serverKey), EMPTY);
        MuxSession server = MuxSession.respondNoise(pipe[1], serverKey)) {
      server.awaitAuthentication();
      int max = Records.MAX_BODY - Frame.HEADER_SIZE - NoiseIk.TAG;
      assertThrows(IllegalArgumentException.class, () -> server.authenticate(new byte[max + 1]));
      byte[] response = new byte[max];
      new Random(2L).nextBytes(response);
      server.authenticate(response);
      assertArrayEquals(response, client.awaitReady());
    }
  }

  @Test
  void authenticationRejectionReturnsUnauthorizedGoAway() throws Exception {
    TestCarrier[] pipe = TestCarrier.pair();
    PrivateKey serverKey = privateKey();
    try (MuxSession client =
            MuxSession.initiateNoise(pipe[0], privateKey(), NoiseIk.publicKey(serverKey), EMPTY);
        MuxSession server = MuxSession.respondNoise(pipe[1], serverKey)) {
      server.awaitAuthentication();
      server.rejectAuthentication();
      assertEquals(UNAUTHORIZED, assertThrows(MuxException.class, client::awaitReady).code());
    }
  }

  @Test
  void unavailableGoAwayCodeIsPreservedDuringNoiseRegistration() throws Exception {
    PrivateKey serverKey = privateKey();
    TestCarrier[] pipe = TestCarrier.pair();
    try (MuxSession server = MuxSession.respondNoise(pipe[0], serverKey);
        TestCarrier peer = pipe[1]) {
      NoiseIk.Result keys =
          NoiseIk.handshake(peer, true, privateKey(), NoiseIk.publicKey(serverKey));
      send(peer, keys, Frame.control(AUTH, 0, EMPTY));
      server.awaitAuthentication();
      send(
          peer,
          keys,
          Frame.control(GOAWAY, 0, ByteBuffer.allocate(8).putInt(0).putInt(UNAVAILABLE).array()));
      assertEquals(UNAVAILABLE, assertThrows(MuxException.class, server::awaitReady).code());
    }
  }

  @Test
  void handshakeAndAuthenticationTimeoutsHaveIndependentDeadlines() throws Exception {
    PrivateKey key = privateKey();
    AtomicLong clock = new AtomicLong();
    TestCarrier[] stalled = TestCarrier.pair();
    try (MuxSession server = new MuxSession(stalled[0], false, key, null, null, clock::get, false);
        TestCarrier peer = stalled[1]) {
      clock.set(TimeUnit.SECONDS.toNanos(10));
      server.tick();
      assertEquals(TIMEOUT, assertThrows(MuxException.class, server::awaitAuthentication).code());
      assertNull(Records.read(peer.input()));
    }

    TestCarrier[] pair = TestCarrier.pair();
    try (MuxSession server = new MuxSession(pair[0], false, key, null, null, clock::get, false);
        TestCarrier peer = pair[1]) {
      clock.set(TimeUnit.SECONDS.toNanos(19));
      server.tick();
      NoiseIk.Result result = NoiseIk.handshake(peer, true, privateKey(), NoiseIk.publicKey(key));
      send(peer, result, Frame.control(AUTH, 0, EMPTY));
      server.awaitAuthentication();
      clock.set(TimeUnit.SECONDS.toNanos(28));
      server.tick();
      assertThrows(IllegalStateException.class, () -> server.open("events", 1, EMPTY));
      clock.set(TimeUnit.SECONDS.toNanos(29));
      server.tick();
      assertEquals(TIMEOUT, assertThrows(MuxException.class, server::awaitReady).code());
      assertNull(Records.read(peer.input()));
    }
  }

  @Test
  void rejectsNonemptyProfileHandshakePayloadAndFramesBeforeAuth() throws Exception {
    PrivateKey key = privateKey();
    byte[] publicKey = NoiseIk.publicKey(key);
    TestCarrier[] first = TestCarrier.pair();
    try (MuxSession server = MuxSession.respondNoise(first[0], key);
        TestCarrier peer = first[1]) {
      NoiseIk noise = new NoiseIk(true, privateKey(), privateKey(), publicKey, NoiseIk.PROLOGUE);
      Records.write(peer.output(), noise.write(bytes("unexpected")));
      assertNull(Records.read(peer.input()));
      assertEquals(PROTOCOL_ERROR, assertThrows(MuxException.class, server::awaitReady).code());
    }
    TestCarrier[] second = TestCarrier.pair();
    try (MuxSession server = MuxSession.respondNoise(second[0], key);
        TestCarrier peer = second[1]) {
      NoiseIk.Result result = NoiseIk.handshake(peer, true, privateKey(), publicKey);
      send(peer, result, new Frame(OPEN, 0, 1, 1, new byte[] {1, 'x'}));
      Frame reply = Frame.decode(result.receiver().decrypt(Records.read(peer.input())));
      assertEquals(GOAWAY, reply.type());
      assertEquals(PROTOCOL_ERROR, reply.intAt(4));
      assertNull(Records.read(peer.input()));
    }
  }

  @Test
  void corruptedTransportCiphertextClosesWithoutReply() throws Exception {
    PrivateKey key = privateKey();
    TestCarrier[] pipe = TestCarrier.pair();
    try (MuxSession server = MuxSession.respondNoise(pipe[0], key);
        TestCarrier peer = pipe[1]) {
      NoiseIk.handshake(peer, true, privateKey(), NoiseIk.publicKey(key));
      Records.write(peer.output(), new byte[Frame.HEADER_SIZE + NoiseIk.TAG]);
      assertNull(Records.read(peer.input()));
      assertThrows(IOException.class, server::awaitReady);
    }
  }

  private static void send(TestCarrier peer, NoiseIk.Result keys, Frame frame) throws Exception {
    Records.write(peer.output(), keys.sender().encrypt(frame.encode()));
  }

  private static PrivateKey privateKey() throws Exception {
    return KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate();
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }
}
