package fun.fengwk.kkstudio.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Timeout.ThreadMode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.nio.ByteBuffer;
import java.util.Arrays;

@Timeout(value = 10, threadMode = ThreadMode.SEPARATE_THREAD)
class MuxMessagesTest {
  @Test
  void roundTripsConsecutiveMessagesAcrossDataFramesAndFin() throws Exception {
    TestCarrier[] pair = TestCarrier.pair();
    try (MuxSession sender = MuxSession.plaintext(pair[0], true);
        MuxSession receiver = MuxSession.plaintext(pair[1], false)) {
      MuxStream out = sender.open("messages", 2, Frame.EMPTY);
      MuxStream in = receiver.accept();
      in.acknowledge(Frame.EMPTY);
      out.awaitAcknowledgment();
      byte[] large = new byte[Frame.MAX_DATA + 1];
      Arrays.fill(large, (byte) 42);
      MuxMessages.write(out.output(), large, large.length);
      MuxMessages.write(out.output(), new byte[] {7}, large.length);
      out.output().close();
      assertArrayEquals(large, MuxMessages.read(in.input(), large.length));
      assertArrayEquals(new byte[] {7}, MuxMessages.read(in.input(), large.length));
      assertNull(MuxMessages.read(in.input(), large.length));
    }
  }

  @Test
  void writesBigEndianLengthAndRejectsBadSizesWithoutWriting() throws Exception {
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    assertThrows(IllegalArgumentException.class, () -> MuxMessages.write(output, new byte[0], 1));
    assertThrows(IllegalArgumentException.class, () -> MuxMessages.write(output, new byte[2], 1));
    assertThrows(IllegalArgumentException.class, () -> MuxMessages.write(output, new byte[1], 0));
    assertEquals(0, output.size());
    MuxMessages.write(output, new byte[] {4, 5}, 2);
    assertArrayEquals(new byte[] {0, 0, 0, 2, 4, 5}, output.toByteArray());
  }

  @Test
  void rejectsMalformedUnsignedLengthsBeforeReadingBodyAndDistinguishesTruncation() {
    for (int length : new int[] {0, 3, 0x80000000, -1}) {
      byte[] bytes = ByteBuffer.allocate(5).putInt(length).put((byte) 42).array();
      ByteArrayInputStream input = new ByteArrayInputStream(bytes);
      assertThrows(MuxException.class, () -> MuxMessages.read(input, 2));
      assertEquals(42, input.read());
    }
    for (byte[] bytes : new byte[][] {{0, 0, 0}, {0, 0, 0, 2, 42}}) {
      assertThrows(EOFException.class, () -> MuxMessages.read(new ByteArrayInputStream(bytes), 2));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> MuxMessages.read(new ByteArrayInputStream(Frame.EMPTY), 0));
  }
}
