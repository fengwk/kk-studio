package fun.fengwk.kkstudio.mux;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/** Length-prefixed messages over a Mux byte stream, independent of DATA frame boundaries. */
public final class MuxMessages {
  private MuxMessages() {}

  /** Read one message body, or return null at EOF before the next length prefix. */
  public static byte[] read(InputStream input, int maxBytes) throws IOException {
    checkMaximum(maxBytes);
    byte[] header = input.readNBytes(4);
    if (header.length == 0) {
      return null;
    }
    if (header.length != 4) {
      throw new EOFException("Truncated Mux message length");
    }
    long size = Integer.toUnsignedLong(ByteBuffer.wrap(header).getInt());
    if (size == 0 || size > maxBytes) {
      throw Frame.protocol("Invalid Mux message length: " + size);
    }
    byte[] body = input.readNBytes((int) size);
    if (body.length != size) {
      throw new EOFException("Truncated Mux message body");
    }
    return body;
  }

  /** Write one message body with its unsigned big-endian length prefix. Does not flush. */
  public static void write(OutputStream output, byte[] message, int maxBytes) throws IOException {
    checkMaximum(maxBytes);
    if (message.length == 0 || message.length > maxBytes) {
      throw new IllegalArgumentException("Invalid Mux message length: " + message.length);
    }
    output.write(ByteBuffer.allocate(4).putInt(message.length).array());
    output.write(message);
  }

  private static void checkMaximum(int maxBytes) {
    if (maxBytes <= 0) {
      throw new IllegalArgumentException("Mux message maximum must be positive");
    }
  }
}
