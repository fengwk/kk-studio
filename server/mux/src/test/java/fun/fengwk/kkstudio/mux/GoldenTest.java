package fun.fengwk.kkstudio.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.util.Arrays;
import java.util.HexFormat;

/** Byte-for-byte tests against the checked-in mux and public-domain Noise vectors. */
class GoldenTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String ROOT = "/fun/fengwk/kkstudio/mux/golden/";

  @Test
  void frameFixturesEncodeDecodeAndRejectEveryInvalidEntry() throws Exception {
    JsonNode fixtures = fixture("frames.json");
    for (JsonNode item : fixtures.path("frames")) {
      byte[] record = hex(item.path("recordHex").asText());
      Frame frame = Frame.decode(body(record));
      assertEquals(
          Frame.Type.valueOf(item.path("type").asText()), frame.type(), item.path("name").asText());
      assertEquals(item.path("flags").asInt(), frame.flags());
      assertEquals(item.path("priority").asInt(), frame.priority());
      assertEquals(item.path("streamId").asInt(), frame.streamId());
      assertArrayEquals(hex(item.path("payloadHex").asText()), frame.payload());
      assertArrayEquals(record, record(frame.encode()), item.path("name").asText());
    }

    for (JsonNode item : fixtures.path("largeFrames")) {
      byte[] payload = repeated(item.path("payloadRepeat"));
      Frame frame =
          new Frame(
              Frame.Type.valueOf(item.path("type").asText()),
              item.path("flags").asInt(),
              item.path("priority").asInt(),
              item.path("streamId").asInt(),
              payload);
      byte[] expected = recordWithRepeatedPayload(item);
      assertArrayEquals(expected, record(frame.encode()), item.path("name").asText());
      assertArrayEquals(payload, Frame.decode(body(expected)).payload());
    }

    for (JsonNode item : fixtures.path("invalid")) {
      byte[] record = hex(item.path("recordHex").asText());
      assertProtocolError(() -> Frame.decode(body(record)), item.path("name").asText());
    }
    for (JsonNode item : fixtures.path("largeInvalid")) {
      assertProtocolError(
          () -> Frame.decode(body(recordWithRepeatedPayload(item))), item.path("name").asText());
    }
  }

  @Test
  @Timeout(10)
  void peerGoAwayStopsLocalOpensButDoesNotRefuseInFlightPeerOpen() throws Exception {
    JsonNode frames = fixture("frames.json").path("frames");
    TestCarrier[] pair = TestCarrier.pair();
    try (var peer = pair[0];
        var session = MuxSession.plaintext(pair[1], false)) {
      peer.output().write(goldenRecord(frames, "goaway-no-streams"));
      // PING's reply proves the preceding GOAWAY has been processed on the same connection.
      peer.output().write(goldenRecord(frames, "ping"));
      assertArrayEquals(goldenRecord(frames, "ping-ack"), record(Records.read(peer.input())));
      assertEquals(
          MuxException.REFUSED_STREAM,
          assertThrows(MuxException.class, () -> session.open("test", 0, new byte[0])).code());

      peer.output().write(goldenRecord(frames, "open-events"));
      MuxStream incoming = session.accept();
      assertEquals("events", incoming.name());
      incoming.acknowledge(new byte[0]);
      assertArrayEquals(goldenRecord(frames, "open-ack-empty"), record(Records.read(peer.input())));

      // Only our own GOAWAY cuts off the peer's OPENs.
      session.goAway(MuxException.NO_ERROR, "");
      Frame goAway = Frame.decode(Records.read(peer.input()));
      assertEquals(Frame.Type.GOAWAY, goAway.type());
      assertEquals(1, goAway.intAt(0));
      Records.write(
          peer.output(), new Frame(Frame.Type.OPEN, 0, 1, 3, new byte[] {1, 'x'}).encode());
      Frame rst = Frame.decode(Records.read(peer.input()));
      assertEquals(Frame.Type.RST, rst.type());
      assertEquals(3, rst.streamId());
      assertEquals(MuxException.REFUSED_STREAM, rst.intAt(0));
    }
  }

  @Test
  void recordsHandleFragmentationCoalescingMaximumAndInvalidBoundaries() throws Exception {
    byte[] first = {1, 2, 3};
    byte[] second = {4, 5};
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    Records.write(output, first);
    Records.write(output, second);
    byte[] coalesced = output.toByteArray();
    ByteArrayInputStream input = new ByteArrayInputStream(coalesced);
    assertArrayEquals(first, Records.read(input));
    assertArrayEquals(second, Records.read(input));
    assertNull(Records.read(input));

    byte[] max = new byte[Records.MAX_BODY];
    Arrays.fill(max, (byte) 0x5a);
    output.reset();
    Records.write(output, max);
    assertArrayEquals(max, Records.read(new FragmentedInputStream(output.toByteArray())));

    assertThrows(MuxException.class, () -> Records.write(new ByteArrayOutputStream(), new byte[0]));
    assertThrows(
        MuxException.class,
        () -> Records.write(new ByteArrayOutputStream(), new byte[Records.MAX_BODY + 1]));
    assertThrows(MuxException.class, () -> Records.read(new ByteArrayInputStream(new byte[] {0})));
    assertThrows(
        MuxException.class, () -> Records.read(new ByteArrayInputStream(new byte[] {0, 0})));
    assertThrows(
        MuxException.class, () -> Records.read(new ByteArrayInputStream(new byte[] {0, 3, 1, 2})));
    assertThrows(
        MuxException.class,
        () -> {
          ByteArrayInputStream trailingHeader = new ByteArrayInputStream(new byte[] {0, 1, 1, 0});
          Records.read(trailingHeader);
          Records.read(trailingHeader);
        });
  }

  @Test
  void noiseIkMatchesCacophonyForBothHandshakeRolesAndMessageDirections() throws Exception {
    JsonNode vector = fixture("noise-ik-cacophony.json").path("vectors").get(0);
    PrivateKey initiatorStatic = privateKey(vector.path("init_static").asText());
    PrivateKey initiatorEphemeral = privateKey(vector.path("init_ephemeral").asText());
    PrivateKey responderStatic = privateKey(vector.path("resp_static").asText());
    PrivateKey responderEphemeral = privateKey(vector.path("resp_ephemeral").asText());
    byte[] prologue = hex(vector.path("init_prologue").asText());
    byte[] initiatorPublic = NoiseIk.publicKey(initiatorStatic);
    byte[] responderPublic = NoiseIk.publicKey(responderStatic);
    assertArrayEquals(hex(vector.path("init_remote_static").asText()), responderPublic);

    NoiseIk initiator =
        new NoiseIk(true, initiatorStatic, initiatorEphemeral, responderPublic, prologue);
    NoiseIk responder = new NoiseIk(false, responderStatic, responderEphemeral, null, prologue);
    JsonNode messages = vector.path("messages");
    byte[] first = assertHandshakeMessage(initiator, responder, messages.get(0));
    assertHandshakeMessage(responder, initiator, messages.get(1));
    NoiseIk.Result initiatorResult = initiator.split();
    NoiseIk.Result responderResult = responder.split();

    assertArrayEquals(hex(vector.path("handshake_hash").asText()), initiatorResult.hash());
    assertArrayEquals(initiatorResult.hash(), responderResult.hash());
    assertArrayEquals(initiatorPublic, responderResult.remoteStatic());
    assertArrayEquals(responderPublic, initiatorResult.remoteStatic());
    assertThrows(IllegalStateException.class, () -> initiator.write(new byte[0]));
    assertThrows(IllegalStateException.class, () -> responder.read(first));

    for (int index = 2; index < messages.size(); index++) {
      JsonNode message = messages.get(index);
      byte[] plain = hex(message.path("payload").asText());
      byte[] expectedCiphertext = hex(message.path("ciphertext").asText());
      if ((index & 1) == 0) {
        assertArrayEquals(
            expectedCiphertext,
            initiatorResult.sender().encrypt(plain),
            "initiator message " + index);
        assertArrayEquals(
            plain,
            responderResult.receiver().decrypt(expectedCiphertext),
            "responder receives " + index);
      } else {
        assertArrayEquals(
            expectedCiphertext,
            responderResult.sender().encrypt(plain),
            "responder message " + index);
        assertArrayEquals(
            plain,
            initiatorResult.receiver().decrypt(expectedCiphertext),
            "initiator receives " + index);
      }
    }
  }

  @Test
  void noiseIkMatchesGoGeneratedMuxProfileVector() throws Exception {
    JsonNode vector = fixture("noise-kk-profile.json");
    PrivateKey initiatorStatic = privateKey(vector.path("initiator_static_private").asText());
    PrivateKey initiatorEphemeral = privateKey(vector.path("initiator_ephemeral_private").asText());
    PrivateKey responderStatic = privateKey(vector.path("responder_static_private").asText());
    PrivateKey responderEphemeral = privateKey(vector.path("responder_ephemeral_private").asText());
    byte[] responderPublic = hex(vector.path("responder_static_public").asText());
    assertArrayEquals(responderPublic, MuxSession.noisePublicKey(responderStatic));

    NoiseIk initiator =
        new NoiseIk(
            true,
            initiatorStatic,
            initiatorEphemeral,
            responderPublic,
            hex(vector.path("prologue").asText()));
    NoiseIk responder =
        new NoiseIk(
            false,
            responderStatic,
            responderEphemeral,
            null,
            hex(vector.path("prologue").asText()));
    JsonNode messages = vector.path("handshake_messages");
    byte[] first = hex(messages.get(0).asText());
    assertArrayEquals(first, initiator.write(new byte[0]));
    assertArrayEquals(new byte[0], responder.read(first));
    byte[] second = hex(messages.get(1).asText());
    assertArrayEquals(second, responder.write(new byte[0]));
    assertArrayEquals(new byte[0], initiator.read(second));

    NoiseIk.Result initiatorKeys = initiator.split();
    NoiseIk.Result responderKeys = responder.split();
    assertArrayEquals(hex(vector.path("handshake_hash").asText()), initiatorKeys.hash());
    assertArrayEquals(initiatorKeys.hash(), responderKeys.hash());
    JsonNode frames = vector.path("frames");
    for (int i = 0; i < frames.size(); i++) {
      JsonNode item = frames.get(i);
      byte[] plaintext = hex(item.path("plaintext").asText());
      byte[] ciphertext = hex(item.path("ciphertext").asText());
      assertArrayEquals(ciphertext, initiatorKeys.sender().encrypt(plaintext));
      assertArrayEquals(plaintext, responderKeys.receiver().decrypt(ciphertext));
    }
  }

  @Test
  void noiseAuthenticationAndLowOrderPeerKeysAreRejected() throws Exception {
    byte[] key = new byte[32];
    NoiseIk.CipherState sender = new NoiseIk.CipherState(key.clone());
    NoiseIk.CipherState receiver = new NoiseIk.CipherState(key.clone());
    byte[] ciphertext = sender.encrypt(new byte[] {1, 2, 3});
    ciphertext[0] ^= 1;
    byte[] corrupted = ciphertext;
    assertThrows(GeneralSecurityException.class, () -> receiver.decrypt(corrupted));

    PrivateKey staticKey =
        privateKey("e61ef9919cde45dd5f82166404bd08e38bceb5dfdfded0a34c8df7ed542214d1");
    PrivateKey ephemeralKey =
        privateKey("893e28b9dc6ca8d611ab664754b8ceb7bac5117349a4439a6b0569da977c464a");
    NoiseIk responder = new NoiseIk(false, staticKey, ephemeralKey, null, new byte[0]);
    assertThrows(
        GeneralSecurityException.class, () -> responder.read(new byte[32 + 32 + NoiseIk.TAG]));
  }

  private static JsonNode fixture(String name) throws IOException {
    try (var input = GoldenTest.class.getResourceAsStream(ROOT + name)) {
      assertNotNull(input, name);
      return JSON.readTree(input);
    }
  }

  private static byte[] goldenRecord(JsonNode frames, String name) {
    for (JsonNode item : frames) {
      if (name.equals(item.path("name").asText())) {
        return hex(item.path("recordHex").asText());
      }
    }
    throw new AssertionError("Missing golden frame: " + name);
  }

  private static byte[] repeated(JsonNode node) {
    byte[] result = new byte[node.path("count").asInt()];
    Arrays.fill(result, hex(node.path("byteHex").asText())[0]);
    return result;
  }

  private static byte[] assertHandshakeMessage(NoiseIk from, NoiseIk to, JsonNode message)
      throws GeneralSecurityException {
    byte[] payload = hex(message.path("payload").asText());
    byte[] ciphertext = hex(message.path("ciphertext").asText());
    assertArrayEquals(ciphertext, from.write(payload));
    assertArrayEquals(payload, to.read(ciphertext));
    return ciphertext;
  }

  private static byte[] recordWithRepeatedPayload(JsonNode item) {
    byte[] prefix = hex(item.path("recordPrefixHex").asText());
    byte[] payload = repeated(item.path("payloadRepeat"));
    byte[] result = Arrays.copyOf(prefix, prefix.length + payload.length);
    System.arraycopy(payload, 0, result, prefix.length, payload.length);
    return result;
  }

  private static byte[] body(byte[] record) throws IOException {
    ByteArrayInputStream input = new ByteArrayInputStream(record);
    byte[] result = Records.read(input);
    assertNull(Records.read(input), "Golden has exactly one record");
    return result;
  }

  private static byte[] record(byte[] body) throws IOException {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    Records.write(output, body);
    return output.toByteArray();
  }

  private static byte[] hex(String value) {
    return HexFormat.of().parseHex(value);
  }

  private static PrivateKey privateKey(String littleEndianHex) throws GeneralSecurityException {
    byte[] raw = hex(littleEndianHex);
    return KeyFactory.getInstance("X25519")
        .generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, raw));
  }

  private static void assertProtocolError(ThrowingRunnable action, String context) {
    MuxException error = assertThrows(MuxException.class, action::run, context);
    assertEquals(MuxException.PROTOCOL_ERROR, error.code());
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  /** Supplies one byte per read to exercise partial headers and bodies. */
  private static final class FragmentedInputStream extends InputStream {
    private final ByteArrayInputStream input;

    FragmentedInputStream(byte[] bytes) {
      input = new ByteArrayInputStream(bytes);
    }

    @Override
    public int read() {
      return input.read();
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
      return input.read(bytes, offset, Math.min(length, 1));
    }
  }
}
