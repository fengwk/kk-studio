package fun.fengwk.kkstudio.platform.daemon.protocol;

import fun.fengwk.kkstudio.mux.MuxMessages;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Test-only reader for valid outbound control frames. */
public final class ControlProtocolFrameReader {

  private ControlProtocolFrameReader() {}

  public static Envelope readControlFrame(InputStream input) throws IOException {
    byte[] payload = MuxMessages.read(input, ControlFraming.MAX_MESSAGE_BYTES);
    if (payload == null) {
      throw new EOFException();
    }
    return ControlProtocolCodec.decodeBinary(payload);
  }
}
