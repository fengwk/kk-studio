package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.util.concurrent.LinkedBlockingQueue;

class MuxWebSocketTestClientTest {
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 2, 3, 4, 5})
  void onlyFrameBoundaryIsCleanEof(int trailingBytes) throws Exception {
    var input =
        new ByteArrayInputStream(
            new byte[] {0, 0, 0, 1, 'x', 0, 0, 0, 2, 'y'}, 0, 5 + trailingBytes);
    var messages = new LinkedBlockingQueue<String>();
    if (trailingBytes == 0) {
      MuxWebSocketTestClient.readEvents(input, messages);
    } else {
      assertThrows(EOFException.class, () -> MuxWebSocketTestClient.readEvents(input, messages));
    }
    assertEquals("x", messages.remove());
    assertEquals(0, messages.size());
  }
}
