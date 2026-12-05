package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.mux.MuxTransport;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;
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
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

/** Tests IDE exchanges and control framing after fixture AUTH, not daemon registration. */
@EnabledIfEnvironmentVariable(named = "IDE_MUX_TEST_PEER", matches = ".+")
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxIdeCrossLanguageTest {
  private static final String VIEW_ID = "7e0f462d-09a2-4d04-a173-c3c77ede83e0";

  @Test
  void goUpstreamStatusHeadersAndBytesAreIndependentOfTheMuxAck() throws Exception {
    var key = KeyPairGenerator.getInstance("X25519").generateKeyPair().getPrivate();
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      listener.setSoTimeout(5000);
      ProcessBuilder builder =
          new ProcessBuilder(
                  System.getenv("IDE_MUX_TEST_PEER"), "-test.run=^TestIDEMuxInteropPeer$")
              .inheritIO();
      builder.environment().put("IDE_MUX_TEST_ADDR", "127.0.0.1:" + listener.getLocalPort());
      builder
          .environment()
          .put("IDE_MUX_TEST_STUDIO_KEY", HexFormat.of().formatHex(MuxSession.noisePublicKey(key)));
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
          assertUpgradeRejected(studio);
          assertUpgradeAndHalfClose(studio);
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
    Envelope received = ControlProtocolCodec.readFrame(control.input());
    assertEquals(MessageType.HEARTBEAT, received.getMessageType());
    assertEquals(-1, control.input().read());
    control.output().write(ControlProtocolCodec.encodeFrame(received));
    control.output().close();
  }

  private static void assertStaleBindingRejected(MuxSession studio) throws IOException {
    try (MuxIdeStream exchange =
        MuxIdeStream.open(studio, request("/range", false).setBindingEpoch(41).build())) {
      MuxException error = assertThrows(MuxException.class, exchange::readResponse);
      assertEquals(MuxException.UNAUTHORIZED, error.code());
    }
  }

  private static void assertRange(MuxSession studio) throws IOException {
    var request =
        request("/range?v=one%20two", false).addHeaders(header("Range", "bytes=1-2")).build();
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
        request("/upload", false)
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

  private static void assertUpgradeRejected(MuxSession studio) throws IOException {
    try (MuxIdeStream exchange = MuxIdeStream.open(studio, request("/refused", true).build())) {
      IdeStreamResponse response = exchange.readResponse();
      assertEquals(403, response.getStatus());
      assertFalse(response.getWebsocketAccepted());
      assertTrue(response.getHeadersList().contains(header("X-Refused", "true")));
      exchange.output().close();
      assertEquals("refused", utf8(exchange.input().readAllBytes()));
    }
  }

  private static void assertUpgradeAndHalfClose(MuxSession studio) throws IOException {
    var request =
        request("/socket", true)
            .addHeaders(header("Sec-WebSocket-Protocol", "mux-fixture"))
            .addHeaders(header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ=="))
            .addHeaders(header("Sec-WebSocket-Version", "13"))
            .build();
    try (MuxIdeStream exchange = MuxIdeStream.open(studio, request)) {
      IdeStreamResponse response = exchange.readResponse();
      assertEquals(101, response.getStatus());
      assertTrue(response.getWebsocketAccepted());
      assertTrue(
          response.getHeadersList().stream()
              .anyMatch(
                  h ->
                      h.getName().equalsIgnoreCase("Sec-WebSocket-Accept")
                          && h.getValuesList().contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")));
      assertEquals(
          "mux-fixture",
          response.getHeadersList().stream()
              .filter(header -> header.getName().equalsIgnoreCase("Sec-WebSocket-Protocol"))
              .findFirst()
              .orElseThrow()
              .getValues(0));
      exchange.output().write("socket bytes".getBytes(StandardCharsets.UTF_8));
      exchange.output().close();
      assertEquals("echo:socket bytes", utf8(exchange.input().readAllBytes()));
    }
  }

  private static IdeStreamOpen.Builder request(String path, boolean websocket) {
    return IdeStreamOpen.newBuilder()
        .setViewId(VIEW_ID)
        .setBindingEpoch(42)
        .setMethod("GET")
        .setPathAndQuery(path)
        .setWebsocket(websocket)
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
