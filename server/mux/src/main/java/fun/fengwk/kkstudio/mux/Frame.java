package fun.fengwk.kkstudio.mux;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** A Mux frame. Stream IDs use the raw bits of unsigned 32-bit integers. */
public record Frame(Type type, int flags, int priority, int streamId, byte[] payload) {
  public static final int HEADER_SIZE = 12;
  public static final int MAX_DATA = 16384;
  static final byte[] EMPTY = new byte[0];
  static final int MAX_NAME = 32;
  static final int BATCH_CREDIT = 0x01;

  /** Declaration order is the wire type code. */
  public enum Type {
    DATA,
    OPEN,
    OPEN_ACK,
    FIN,
    RST,
    WINDOW_UPDATE,
    PING,
    GOAWAY,
    AUTH,
    AUTH_ACK
  }

  private static final Type[] TYPES = Type.values();

  public Frame {
    Objects.requireNonNull(type);
    payload = payload.clone();
  }

  @Override
  public byte[] payload() {
    return payload.clone();
  }

  byte[] body() {
    return payload;
  }

  public byte[] encode() throws MuxException {
    validate();
    return ByteBuffer.allocate(HEADER_SIZE + payload.length)
        .put((byte) 1)
        .put((byte) type.ordinal())
        .put((byte) flags)
        .put((byte) priority)
        .putInt(streamId)
        .putInt(payload.length)
        .put(payload)
        .array();
  }

  public static Frame decode(byte[] body) throws MuxException {
    if (body.length < HEADER_SIZE || body.length > Records.MAX_BODY) {
      throw protocol("Invalid frame size");
    }
    ByteBuffer buffer = ByteBuffer.wrap(body);
    int version = Byte.toUnsignedInt(buffer.get());
    int type = Byte.toUnsignedInt(buffer.get());
    int flags = Byte.toUnsignedInt(buffer.get());
    int priority = Byte.toUnsignedInt(buffer.get());
    int streamId = buffer.getInt();
    if (version != 1 || type >= TYPES.length || buffer.getInt() != buffer.remaining()) {
      throw protocol("Invalid frame header");
    }
    byte[] payload = new byte[buffer.remaining()];
    buffer.get(payload);
    Frame frame = new Frame(TYPES[type], flags, priority, streamId, payload);
    frame.validate();
    return frame;
  }

  void validate() throws MuxException {
    boolean validId =
        switch (type) {
          case DATA, OPEN, OPEN_ACK, FIN, RST -> streamId != 0;
          case PING, GOAWAY, AUTH, AUTH_ACK -> streamId == 0;
          case WINDOW_UPDATE -> true;
        };
    int allowedFlags =
        switch (type) {
          case PING -> 1;
          case WINDOW_UPDATE -> streamId == 0 ? BATCH_CREDIT : 0;
          default -> 0;
        };
    if (!validId
        || (flags & ~allowedFlags) != 0
        || priority < 0
        || priority > (type == Type.OPEN || type == Type.DATA ? 2 : 0)
        || payload.length > Records.MAX_BODY - HEADER_SIZE) {
      throw protocol("Invalid frame fields");
    }
    boolean validPayload =
        switch (type) {
          case DATA -> payload.length > 0 && payload.length <= MAX_DATA;
          case OPEN -> validName(payload);
          case FIN -> payload.length == 0;
          case RST -> validReason(4);
          case WINDOW_UPDATE -> payload.length == 4 && intAt(0) > 0;
          case PING -> payload.length == 8;
          case GOAWAY -> validReason(8);
          case OPEN_ACK, AUTH, AUTH_ACK -> true;
        };
    if (!validPayload) {
      throw protocol("Invalid " + type + " payload");
    }
  }

  private static boolean validName(byte[] payload) {
    int length = payload.length == 0 ? 0 : Byte.toUnsignedInt(payload[0]);
    if (length == 0 || length > MAX_NAME || length >= payload.length) {
      return false;
    }
    for (int i = 1; i <= length; i++) {
      if (!isNameCharacter(payload[i])) {
        return false;
      }
    }
    return true;
  }

  static boolean isNameCharacter(int c) {
    return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
  }

  private boolean validReason(int offset) {
    if (payload.length < offset || payload.length - offset > 256) {
      return false;
    }
    try {
      StandardCharsets.UTF_8
          .newDecoder()
          .decode(ByteBuffer.wrap(payload, offset, payload.length - offset));
      return true;
    } catch (CharacterCodingException e) {
      return false;
    }
  }

  int intAt(int offset) {
    return ByteBuffer.wrap(payload).getInt(offset);
  }

  String reason(int offset) {
    return new String(payload, offset, payload.length - offset, StandardCharsets.UTF_8);
  }

  static Frame control(Type type, int id, byte[] payload) {
    return new Frame(type, 0, 0, id, payload);
  }

  static MuxException protocol(String detail) {
    return new MuxException(MuxException.PROTOCOL_ERROR, detail);
  }
}
