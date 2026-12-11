package fun.fengwk.kkstudio.platform.daemon.transport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.protobuf.InvalidProtocolBufferException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;
import fun.fengwk.kkstudio.platform.daemon.server.DaemonConnectionIdentity;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MuxIdeStreamTest {
  private static final String VIEW_ID = "11111111-2222-4333-8444-555555555555";
  private static final byte[] EMPTY = new byte[0];

  @Test
  void exchangesRawRequestAndResponseBytesWithIndependentHalfCloses() throws Exception {
    // OPEN binds the view/epoch; response metadata and raw bytes travel separately from
    // OPEN_ACK.
    var identity = new DaemonConnectionIdentity(new EnvironmentId(UUID.randomUUID()), "daemon-1");
    try (var pair = MuxTestPair.open();
        var exchange =
            new DaemonMuxIdeStreams(identity, pair.client(), "ide"::equals).open(request(false))) {
      var peer = pair.peer().accept();
      assertEquals("ide", peer.name());
      assertEquals(request(false), IdeStreamOpen.parseFrom(peer.parameters()));
      peer.acknowledge(EMPTY);

      byte[] requestBody = "request".getBytes(StandardCharsets.UTF_8);
      exchange.write(ByteBuffer.wrap(requestBody)).toCompletableFuture().get(5, TimeUnit.SECONDS);
      exchange.endOutput().toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertArrayEquals(requestBody, peer.input().readAllBytes());
      byte[] metadata = frame(201, false);
      byte[] reply = "reply".getBytes(StandardCharsets.UTF_8);
      peer.output()
          .write(
              ByteBuffer.allocate(metadata.length + reply.length).put(metadata).put(reply).array());
      peer.output().close();
      assertEquals(201, exchange.readResponse().getStatus());
      // The body in the same DATA frame was read ahead into the shared reader.
      assertEquals(reply.length, ((MuxIdeStream) exchange).input().available());
      assertEquals(
          "reply",
          StandardCharsets.UTF_8
              .decode(exchange.read().toCompletableFuture().get(5, TimeUnit.SECONDS))
              .toString());
      assertNull(exchange.read().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void rejectsOversizedOpenMetadata() throws Exception {
    // The application metadata limit is stricter than the Mux frame size.
    try (var pair = MuxTestPair.open()) {
      var tooLarge =
          request(false).toBuilder().setPathAndQuery("/" + "x".repeat(33 * 1024)).build();
      assertEquals(
          "IDE request metadata is too large",
          assertThrows(IOException.class, () -> MuxIdeStream.open(pair.client(), tooLarge))
              .getMessage());
    }
  }

  @Test
  void rejectsNonemptyOpenAckAndCancelsTheExchange() throws Exception {
    // Only application framing carries IDE response metadata; close sends RST rather than FIN.
    try (var pair = MuxTestPair.open()) {
      MuxStream peer;
      try (var exchange = MuxIdeStream.open(pair.client(), request(false))) {
        peer = pair.peer().accept();
        peer.acknowledge(new byte[] {1});
        assertEquals(
            "IDE OPEN_ACK must be empty",
            assertThrows(IOException.class, exchange::readResponse).getMessage());
      }
      assertEquals(
          MuxException.CANCEL, assertThrows(MuxException.class, peer.input()::read).code());
    }
  }

  @Test
  void rejectsInvalidResponseFramingAndStatus() throws Exception {
    // Distinguish malformed lengths, truncated messages, invalid protobuf, and invalid status.
    assertBadResponse(new byte[4], IOException.class, "Invalid IDE response metadata length");
    assertBadResponse(
        ByteBuffer.allocate(4).putInt(32 * 1024 + 1).array(),
        IOException.class,
        "Invalid IDE response metadata length");
    assertBadResponse(
        new byte[] {0, 0, 0, 5, 1}, EOFException.class, "Truncated IDE response metadata");
    assertBadResponse(
        new byte[] {0, 0, 0, 1, (byte) 0xff}, InvalidProtocolBufferException.class, null);
    assertBadResponse(frame(101, true), IOException.class, "Invalid IDE response status");
    assertBadResponse(frame(600, false), IOException.class, "Invalid IDE response status");
  }

  @Test
  void acceptsWebSocketUpgradeAndPropagatesCancellationToAsyncIo() throws Exception {
    // A valid upgrade does not make empty writes valid or hide subsequent stream reset errors.
    try (var pair = MuxTestPair.open();
        var exchange = MuxIdeStream.open(pair.client(), request(true))) {
      var peer = pair.peer().accept();
      peer.acknowledge(EMPTY);
      peer.output().write(frame(101, true));
      assertTrue(exchange.readResponse().getWebsocketAccepted());
      assertThrows(IllegalArgumentException.class, () -> exchange.write(ByteBuffer.allocate(0)));
      exchange.close();
      assertEquals(
          MuxException.CANCEL, assertThrows(MuxException.class, peer.input()::read).code());
      var read = exchange.read().toCompletableFuture();
      var write = exchange.write(ByteBuffer.wrap(new byte[] {1})).toCompletableFuture();
      var end = exchange.endOutput().toCompletableFuture();
      for (var operation : List.of(read, write, end)) {
        assertInstanceOf(
            IOException.class,
            assertThrows(ExecutionException.class, () -> operation.get(5, TimeUnit.SECONDS))
                .getCause());
      }
    }
  }

  private static void assertBadResponse(
      byte[] bytes, Class<? extends IOException> failureType, String message) throws Exception {
    try (var pair = MuxTestPair.open();
        var exchange = MuxIdeStream.open(pair.client(), request(false))) {
      var peer = pair.peer().accept();
      peer.acknowledge(EMPTY);
      peer.output().write(bytes);
      peer.output().close();
      var error = assertThrows(failureType, exchange::readResponse);
      if (message != null) {
        assertEquals(message, error.getMessage());
      }
    }
  }

  private static byte[] frame(int status, boolean upgraded) {
    byte[] payload =
        IdeStreamResponse.newBuilder()
            .setStatus(status)
            .setWebsocketAccepted(upgraded)
            .build()
            .toByteArray();
    return ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
  }

  private static IdeStreamOpen request(boolean websocket) {
    return IdeStreamOpen.newBuilder()
        .setViewId(VIEW_ID)
        .setBindingEpoch(19)
        .setMethod("GET")
        .setPathAndQuery("/test")
        .setWebsocket(websocket)
        .build();
  }
}
