package fun.fengwk.kkstudio.mux;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/** A logical full-duplex stream; there may be one application reader and one writer. */
public final class MuxStream implements MuxTransport {
  final MuxSession session;
  volatile int id;
  final boolean local;
  final int priority;
  final String name;
  final byte[] params;
  byte[] acknowledgment;
  boolean ackDispatched;
  boolean localFin;
  boolean finSent;
  boolean remoteFin;
  IOException failure;
  int sendWindow = MuxSession.STREAM_WINDOW;
  int receiveWindow = MuxSession.STREAM_WINDOW;
  ByteBuffer pending;
  private byte[] buffer;
  private int head;
  private int size;

  MuxStream(MuxSession session, int id, boolean local, int priority, String name, byte[] params) {
    this.session = session;
    this.id = id;
    this.local = local;
    this.priority = priority;
    this.name = name;
    this.params = params;
  }

  /** Unsigned stream identifier, or zero while a local OPEN is still queued for writing. */
  public long id() {
    return Integer.toUnsignedLong(id);
  }

  public String name() {
    return name;
  }

  public byte[] parameters() {
    return params.clone();
  }

  /** Accept an incoming OPEN; no reply data may be sent until after this call. */
  public void acknowledge(byte[] parameters) throws IOException {
    session.acknowledge(this, parameters);
  }

  /** Wait for OPEN_ACK or the stream's termination. Only for the opening side. */
  public byte[] awaitAcknowledgment() throws IOException {
    return session.awaitAcknowledgment(this);
  }

  public void reset(int code, String reason) throws IOException {
    session.reset(this, code, reason);
  }

  /** Abort outstanding directions; use {@code output().close()} for a graceful half-close. */
  @Override
  public void close() throws IOException {
    reset(MuxException.CANCEL, "");
  }

  private final InputStream input =
      new InputStream() {
        @Override
        public int read() throws IOException {
          byte[] single = new byte[1];
          return read(single) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          return length == 0 ? 0 : session.read(MuxStream.this, bytes, offset, length);
        }

        @Override
        public void close() throws IOException {
          MuxStream.this.close();
        }
      };

  private final OutputStream output =
      new OutputStream() {
        @Override
        public void write(int value) throws IOException {
          write(new byte[] {(byte) value});
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
          Objects.checkFromIndexSize(offset, length, bytes.length);
          while (length > 0) {
            int written = session.write(MuxStream.this, bytes, offset, length);
            offset += written;
            length -= written;
          }
        }

        @Override
        public void close() throws IOException {
          session.finish(MuxStream.this);
        }
      };

  @Override
  public InputStream input() {
    return input;
  }

  @Override
  public OutputStream output() {
    return output;
  }

  // Ring storage is allocated on demand and accessed only under the session monitor.
  void append(byte[] data) {
    if (buffer == null || size + data.length > buffer.length) {
      int capacity = buffer == null ? Frame.MAX_DATA : buffer.length * 2;
      byte[] expanded = new byte[Math.max(capacity, size + data.length)];
      if (size > 0) {
        copyOut(expanded, 0, size);
      }
      buffer = expanded;
      head = 0;
    }
    int tail = (head + size) % buffer.length;
    int first = Math.min(data.length, buffer.length - tail);
    System.arraycopy(data, 0, buffer, tail, first);
    System.arraycopy(data, first, buffer, 0, data.length - first);
    size += data.length;
  }

  int buffered() {
    return size;
  }

  int drain(byte[] output, int offset, int length) {
    int count = Math.min(length, size);
    copyOut(output, offset, count);
    head = (head + count) % buffer.length;
    size -= count;
    if (size == 0) {
      discard();
    }
    return count;
  }

  private void copyOut(byte[] output, int offset, int count) {
    int first = Math.min(count, buffer.length - head);
    System.arraycopy(buffer, head, output, offset, first);
    System.arraycopy(buffer, 0, output, offset + first, count - first);
  }

  void discard() {
    buffer = null;
    head = 0;
    size = 0;
  }
}
