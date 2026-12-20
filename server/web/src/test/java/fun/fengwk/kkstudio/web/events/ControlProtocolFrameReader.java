package fun.fengwk.kkstudio.web.events;

import fun.fengwk.kkstudio.mux.MuxMessages;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlFraming;
import fun.fengwk.kkstudio.platform.daemon.protocol.ControlProtocolCodec;
import fun.fengwk.kkstudio.platform.daemon.protocol.Envelope;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Test-only reader for valid outbound control frames. */
final class ControlProtocolFrameReader {

  private ControlProtocolFrameReader() {}

  static Envelope readControlFrame(InputStream input) throws IOException {
    byte[] payload = MuxMessages.read(input, ControlFraming.MAX_MESSAGE_BYTES);
    if (payload == null) {
      throw new EOFException();
    }
    return ControlProtocolCodec.decodeBinary(payload);
  }
}
