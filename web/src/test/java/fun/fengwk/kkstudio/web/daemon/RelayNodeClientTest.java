package fun.fengwk.kkstudio.web.daemon;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;

class RelayNodeClientTest {
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void drainsPendingBytesBeforeRemoteEof(boolean error) throws IOException {
    var hop = new RelayNodeClient.Hop(false);
    WebSocket socket = mock(WebSocket.class);
    hop.onOpen(socket);
    byte[] chunk = {1, 2, 3};
    hop.onBinary(socket, ByteBuffer.wrap(chunk), true);
    if (error) {
      hop.onError(socket, new IOException("peer disconnected"));
    } else {
      hop.onClose(socket, WebSocket.NORMAL_CLOSURE, "peer closed");
    }

    // Previously the terminal callback hid the pending chunk from the first read.
    assertArrayEquals(chunk, hop.input().readNBytes(chunk.length));
    assertEquals(-1, hop.input().read());
    verify(socket, times(1)).request(1);
  }

  @Test
  void localCloseDiscardsPendingEvenAfterRemoteEof() throws IOException {
    var hop = new RelayNodeClient.Hop(false);
    WebSocket socket = mock(WebSocket.class);
    hop.onOpen(socket);
    hop.onBinary(socket, ByteBuffer.wrap(new byte[] {1, 2, 3}), true);
    hop.onError(socket, new IOException("peer disconnected"));
    // Revocation must still discard the chunk, even if it races after remote EOF.
    hop.close();
    assertEquals(-1, hop.input().read());
    verify(socket, times(1)).request(1);
  }
}
