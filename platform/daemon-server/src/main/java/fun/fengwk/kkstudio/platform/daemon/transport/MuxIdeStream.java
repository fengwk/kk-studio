package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** A Studio-initiated IDE exchange on an already registered, READY connection. */
public final class MuxIdeStream implements AutoCloseable {
  private static final int MAX_METADATA_BYTES = 32 * 1024;

  private final MuxStream stream;
  private final boolean websocket;

  private MuxIdeStream(MuxStream stream, boolean websocket) {
    this.stream = stream;
    this.websocket = websocket;
  }

  /** The caller supplies the authorized view and epoch, not values taken from the browser. */
  public static MuxIdeStream open(MuxSession session, IdeStreamOpen request) throws IOException {
    if (request.getSerializedSize() > MAX_METADATA_BYTES) {
      throw new IOException("IDE request metadata is too large");
    }
    return new MuxIdeStream(session.open("ide", 1, request.toByteArray()), request.getWebsocket());
  }

  /** Read the application response, once, before reading the remaining raw response bytes. */
  public IdeStreamResponse readResponse() throws IOException {
    if (stream.awaitAcknowledgment().length != 0) {
      throw new IOException("IDE OPEN_ACK must be empty");
    }
    DataInputStream input = new DataInputStream(stream.input());
    int length = input.readInt();
    if (length < 1 || length > MAX_METADATA_BYTES) {
      throw new IOException("Invalid IDE response metadata length");
    }
    byte[] payload = input.readNBytes(length);
    if (payload.length != length) {
      throw new EOFException("Truncated IDE response metadata");
    }
    IdeStreamResponse response = IdeStreamResponse.parseFrom(payload);
    int status = response.getStatus();
    if (response.getWebsocketAccepted()
        ? !websocket || status != 101
        : status < 200 || status > 599) {
      throw new IOException("Invalid IDE response status");
    }
    return response;
  }

  /** Remaining bytes after {@link #readResponse()}; FIN is EOF, while RST is an error. */
  public InputStream input() {
    return stream.input();
  }

  /** Request body or raw WebSocket bytes; closing only this output sends FIN. */
  public OutputStream output() {
    return stream.output();
  }

  @Override
  public void close() throws IOException {
    stream.close();
  }
}
