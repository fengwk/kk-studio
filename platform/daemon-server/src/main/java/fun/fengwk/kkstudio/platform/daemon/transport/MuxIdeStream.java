package fun.fengwk.kkstudio.platform.daemon.transport;

import fun.fengwk.kkstudio.mux.MuxSession;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.daemon.ide.EnvironmentIdeStream;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamOpen;
import fun.fengwk.kkstudio.platform.daemon.protocol.IdeStreamResponse;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;

/** A Studio-initiated IDE exchange on an already registered, READY connection. */
public final class MuxIdeStream implements EnvironmentIdeStream.Exchange {
  private static final int MAX_METADATA_BYTES = 32 * 1024;
  private static final Executor VIRTUAL_EXECUTOR = command -> Thread.ofVirtual().start(command);

  private final MuxStream stream;
  private final DataInputStream input;
  private final boolean websocket;

  private MuxIdeStream(MuxStream stream, boolean websocket) {
    this.stream = stream;
    this.input = new DataInputStream(new BufferedInputStream(stream.input()));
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
    return input;
  }

  /** Raw request body or WebSocket bytes; closing only this output sends FIN. */
  public OutputStream output() {
    return stream.output();
  }

  @Override
  public CompletionStage<ByteBuffer> read() {
    return CompletableFuture.supplyAsync(
        () -> {
          try {
            byte[] bytes = new byte[16 * 1024];
            int count = input().read(bytes);
            return count < 0 ? null : ByteBuffer.wrap(bytes, 0, count);
          } catch (IOException error) {
            throw new CompletionException(error);
          }
        },
        VIRTUAL_EXECUTOR);
  }

  /** Request body or raw WebSocket bytes; closing only this output sends FIN. */
  @Override
  public CompletionStage<Void> write(ByteBuffer source) {
    if (source == null || !source.hasRemaining()) {
      throw new IllegalArgumentException("source must have remaining bytes");
    }
    byte[] bytes = new byte[source.remaining()];
    source.get(bytes);
    return CompletableFuture.runAsync(
        () -> {
          try {
            output().write(bytes);
          } catch (IOException error) {
            throw new CompletionException(error);
          }
        },
        VIRTUAL_EXECUTOR);
  }

  @Override
  public CompletionStage<Void> endOutput() {
    return CompletableFuture.runAsync(
        () -> {
          try {
            output().close();
          } catch (IOException error) {
            throw new CompletionException(error);
          }
        },
        VIRTUAL_EXECUTOR);
  }

  @Override
  public void close() {
    try {
      stream.close();
    } catch (IOException ignored) {
      // Closing is best effort after the exchange has failed or completed.
    }
  }
}
