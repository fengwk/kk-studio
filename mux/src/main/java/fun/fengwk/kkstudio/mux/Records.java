package fun.fengwk.kkstudio.mux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** Mux record framing, independent of the contents or carrier message boundaries. */
public final class Records {
  public static final int MAX_BODY = 65535;

  private Records() {}

  /** Returns null only for EOF at a record boundary. */
  public static byte[] read(InputStream input) throws IOException {
    int high = input.read();
    if (high < 0) {
      return null;
    }
    int low = input.read();
    if (low < 0) {
      throw Frame.protocol("Truncated record header");
    }
    int length = (high << 8) | low;
    if (length == 0) {
      throw Frame.protocol("Empty record");
    }
    byte[] body = input.readNBytes(length);
    if (body.length != length) {
      throw Frame.protocol("Truncated record body");
    }
    return body;
  }

  /** Writes one complete record in one call, permitting message-based carriers. */
  public static void write(OutputStream output, byte[] body) throws IOException {
    if (body.length == 0 || body.length > MAX_BODY) {
      throw Frame.protocol("Invalid record body length");
    }
    byte[] record = new byte[2 + body.length];
    record[0] = (byte) (body.length >>> 8);
    record[1] = (byte) body.length;
    System.arraycopy(body, 0, record, 2, body.length);
    output.write(record);
    output.flush();
  }
}
