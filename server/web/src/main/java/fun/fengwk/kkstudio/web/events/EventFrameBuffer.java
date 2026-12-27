package fun.fengwk.kkstudio.web.events;

import tools.jackson.core.JacksonException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Optional;
import java.util.function.Consumer;

/** Stop the JSON generator on the first write exceeding the single-message budget. */
final class EventFrameBuffer extends OutputStream {
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final long limit;

  private EventFrameBuffer(long limit) {
    this.limit = limit;
  }

  static Optional<byte[]> encode(long limit, Consumer<OutputStream> writer) {
    var buffer = new EventFrameBuffer(limit);
    try {
      writer.accept(buffer);
      return Optional.of(buffer.bytes.toByteArray());
    } catch (JacksonException ex) {
      for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
        if (cause instanceof FrameTooLarge) {
          return Optional.empty();
        }
      }
      throw ex;
    }
  }

  @Override
  public void write(int value) throws IOException {
    checkSize(1);
    bytes.write(value);
  }

  @Override
  public void write(byte[] data, int offset, int length) throws IOException {
    checkSize(length);
    bytes.write(data, offset, length);
  }

  private void checkSize(int length) throws IOException {
    if (length > limit - bytes.size()) {
      throw new FrameTooLarge();
    }
  }

  private static final class FrameTooLarge extends IOException {}
}
