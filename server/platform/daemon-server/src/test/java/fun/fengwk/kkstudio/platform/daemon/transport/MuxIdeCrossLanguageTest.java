package fun.fengwk.kkstudio.platform.daemon.transport;

import static fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolFrameReader.readControlFrame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityHandshake;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilitySelection;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.EndToEndOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
import fun.fengwk.kkstudio.platform.daemon.protocol.Grant;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantKey;
import fun.fengwk.kkstudio.platform.daemon.protocol.GrantUpdate;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamHeader;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;
import fun.fengwk.kkstudio.platform.daemon.protocol.MessageType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/** Tests IDE exchanges and control framing after fixture AUTH, not daemon registration. */
@EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxIdeCrossLanguageTest {
  private static final String VIEW_ID = "7e0f462d-09a2-4d04-a173-c3c77ede83e0";

  @Test
  void goUpstreamStatusHeadersAndBytesAreIndependentOfTheMuxAck() throws Exception {
    var keyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    var key = keyPair.getPrivate();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(5000);
      ProcessBuilder builder =
          new ProcessBuilder(
                  System.getenv("IDE_MUX_TEST_PEER"), "-test.run=^TestIDEMuxInteropPeer$")
              .inheritIO();
      builder.environment().put("IDE_MUX_TEST_ADDR", "127.0.0.1:" + listener.getLocalPort());
      builder
          .environment()
          .put(
              "IDE_MUX_TEST_STUDIO_KEY",
              HexFormat.of().formatHex(X25519TestKeys.rawPublicKey(keyPair.getPublic())));
      Process peer = builder.start();
      try {
        try (Socket socket = listener.accept();
            MuxSession studio = MuxSession.respondNoise(carrier(socket), key)) {
          assertEquals("ide-fixture", utf8(studio.awaitAuthentication().payload()));
          studio.authenticate(new byte[0]);
          studio.awaitReady();
          assertControlFrame(studio);
          assertStaleBindingRejected(studio);
          assertRange(studio);
          assertRequestBody(studio);
          assertGoGrantLifecycle(studio);
        }
        assertTrue(peer.waitFor(5, TimeUnit.SECONDS), "Go fixture did not exit");
        assertEquals(0, peer.exitValue());
      } finally {
        if (peer.isAlive()) {
          peer.destroyForcibly();
          peer.waitFor(5, TimeUnit.SECONDS);
        }
      }
    }
  }

  private static void assertControlFrame(MuxSession studio) throws IOException {
    MuxStream control = studio.accept();
    assertEquals("control", control.name());
    assertEquals(0, control.parameters().length);
    control.acknowledge(new byte[0]);
    Envelope received = readControlFrame(control.input());
    assertEquals(MessageType.HEARTBEAT, received.getMessageType());
    assertEquals(-1, control.input().read());
    control.output().write(ControlProtocolCodec.encodeFrame(received));
    control.output().close();
  }

  private static void assertStaleBindingRejected(MuxSession studio) throws IOException {
    try (MuxIdeStream exchange =
        MuxIdeStream.open(studio, request("/range").setBindingEpoch(41).build())) {
      MuxException error = assertThrows(MuxException.class, exchange::readResponse);
      assertEquals(MuxException.UNAUTHORIZED, error.code());
    }
  }

  private static void assertRange(MuxSession studio) throws IOException {
    var request = request("/range?v=one%20two").addHeaders(header("Range", "bytes=1-2")).build();
    try (MuxIdeStream exchange = MuxIdeStream.open(studio, request)) {
      exchange.output().close();
      IdeStreamResponse response = exchange.readResponse();
      assertEquals(206, response.getStatus());
      assertTrue(response.getHeadersList().contains(header("Content-Range", "bytes 1-2/4")));
      assertEquals("bc", utf8(exchange.input().readAllBytes()));
    }
  }

  private static void assertRequestBody(MuxSession studio) throws IOException {
    var request =
        request("/upload")
            .setMethod("POST")
            .setContentLength(4)
            .addHeaders(header("Content-Type", "application/octet-stream"))
            .build();
    try (MuxIdeStream exchange = MuxIdeStream.open(studio, request)) {
      exchange.output().write("body".getBytes(StandardCharsets.UTF_8));
      exchange.output().close();
      assertEquals(201, exchange.readResponse().getStatus());
      assertEquals(-1, exchange.input().read());
    }
  }

  private static void assertGoGrantLifecycle(MuxSession studio) throws Exception {
    MuxStream keyStream = studio.accept();
    assertEquals("fixture-relay-key", keyStream.name());
    assertEquals(0, keyStream.parameters().length);
    keyStream.acknowledge(new byte[0]);
    byte[] relayKey = keyStream.input().readNBytes(32);
    assertEquals(32, relayKey.length);
    assertEquals(-1, keyStream.input().read());

    MuxStream capabilities = studio.open("capabilities", 0, new byte[0]);
    assertEquals(0, capabilities.awaitAcknowledgment().length);
    CapabilityHandshake catalog =
        CapabilityHandshake.parseFrom(
            MuxMessages.read(capabilities.input(), ControlFraming.MAX_MESSAGE_BYTES));
    assertTrue(catalog.hasCatalog());
    assertEquals("ide", catalog.getCatalog().getEntries(0).getName());
    MuxMessages.write(
        capabilities.output(),
        CapabilityHandshake.newBuilder()
            .setSelection(CapabilitySelection.newBuilder().addEnabled("ide"))
            .build()
            .toByteArray(),
        ControlFraming.MAX_MESSAGE_BYTES);
    CapabilityHandshake applied =
        CapabilityHandshake.parseFrom(
            MuxMessages.read(capabilities.input(), ControlFraming.MAX_MESSAGE_BYTES));
    assertTrue(applied.hasApplied());

    MuxStream control = studio.accept();
    assertEquals("control", control.name());
    assertEquals(0, control.parameters().length);
    control.acknowledge(new byte[0]);

    var subjectKeyPair = KeyPairGenerator.getInstance("X25519").generateKeyPair();
    ByteString subject =
        ByteString.copyFrom(X25519TestKeys.rawPublicKey(subjectKeyPair.getPublic()));
    GrantKey connectionKey = GrantKey.newBuilder().setSubjectKey(subject).build();
    GrantKey streamKey =
        GrantKey.newBuilder()
            .setSubjectKey(subject)
            .setStreamType("ide-data")
            .setReference(VIEW_ID)
            .build();
    assertGrantAck(control, grantUpdate(1, connectionKey, streamKey), 1);

    MuxSession peer = openRelayPeer(studio, subjectKeyPair.getPrivate(), relayKey);
    try {
      MuxStream first = openGrantedIdeStream(peer);
      assertGrantAck(control, grantUpdate(2, connectionKey, streamKey), 2);
      assertGrantAck(
          control, GrantUpdate.newBuilder().setSequence(3).addRevoked(streamKey).build(), 3);
      MuxException streamRevoked = assertThrows(MuxException.class, () -> first.input().read());
      assertEquals(MuxException.UNAUTHORIZED, streamRevoked.code());
      peer.close();

      try (MuxSession reconnected = openRelayPeer(studio, subjectKeyPair.getPrivate(), relayKey)) {
        assertGrantAck(
            control,
            GrantUpdate.newBuilder()
                .setSequence(4)
                .addGrants(Grant.newBuilder().setKey(streamKey).setBindingEpoch(42))
                .build(),
            4);
        MuxStream connectionBound = openGrantedIdeStream(reconnected);
        assertGrantAck(
            control, GrantUpdate.newBuilder().setSequence(5).addRevoked(connectionKey).build(), 5);
        assertThrows(IOException.class, () -> connectionBound.input().read());
      }
    } finally {
      peer.close();
    }
    control.output().close();
    assertEquals(-1, control.input().read());
  }

  private static GrantUpdate grantUpdate(
      long sequence, GrantKey connectionKey, GrantKey streamKey) {
    return GrantUpdate.newBuilder()
        .setSequence(sequence)
        .addGrants(Grant.newBuilder().setKey(connectionKey))
        .addGrants(Grant.newBuilder().setKey(streamKey).setBindingEpoch(42))
        .build();
  }

  private static MuxSession openRelayPeer(MuxSession studio, PrivateKey subjectKey, byte[] relayKey)
      throws IOException {
    MuxStream relay = studio.open("relay", 1, new byte[0]);
    assertEquals(0, relay.awaitAcknowledgment().length);
    MuxSession peer = MuxSession.initiateNoise(relay, subjectKey, relayKey, new byte[0]);
    peer.awaitReady();
    return peer;
  }

  private static MuxStream openGrantedIdeStream(MuxSession peer) throws IOException {
    MuxStream stream =
        peer.open(
            "ide-data",
            1,
            EndToEndOpen.newBuilder()
                .setReference(VIEW_ID)
                .setBindingEpoch(42)
                .build()
                .toByteArray());
    assertEquals(0, stream.awaitAcknowledgment().length);
    return stream;
  }

  private static void assertGrantAck(MuxStream control, GrantUpdate update, long sequence)
      throws IOException {
    Envelope envelope =
        Envelope.newBuilder()
            .setMessageType(MessageType.GRANT_UPDATE)
            .setEnvironmentId(VIEW_ID)
            .setGrantUpdate(update)
            .build();
    control.output().write(ControlProtocolCodec.encodeFrame(envelope));
    Envelope ack = readControlFrame(control.input());
    assertEquals(MessageType.GRANT_ACK, ack.getMessageType());
    assertEquals(VIEW_ID, ack.getEnvironmentId());
    assertEquals(sequence, ack.getGrantAck().getSequence());
  }

  private static IdeStreamOpen.Builder request(String path) {
    return IdeStreamOpen.newBuilder()
        .setViewId(VIEW_ID)
        .setBindingEpoch(42)
        .setMethod("GET")
        .setPathAndQuery(path)
        .setContentLength(0);
  }

  private static IdeStreamHeader header(String name, String value) {
    return IdeStreamHeader.newBuilder().setName(name).addValues(value).build();
  }

  private static String utf8(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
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
