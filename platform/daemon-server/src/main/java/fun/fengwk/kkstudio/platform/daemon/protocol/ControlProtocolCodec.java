package fun.fengwk.kkstudio.platform.daemon.protocol;

import com.google.protobuf.InvalidProtocolBufferException;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * 控制协议的 protobuf binary codec 与领域映射。
 *
 * <p>负责四字节长度前缀成帧、protobuf 解析/序列化以及 proto 与领域对象的映射。{@link ControlProtocolValidator} 在 {@link
 * #decodeBinary} / {@link #encodeBinary} 的 wire 边界施加一次应用层语义校验；映射方法只转换已校验的 proto，不重复校验。
 */
public final class ControlProtocolCodec {

  /** Control protocol version checked in protected REGISTER. */
  public static final int PROTOCOL_VERSION = 7;

  /** The management family is independent of the negotiated business stream. */
  public static boolean isManagement(MessageType type) {
    return switch (type) {
      case SETTINGS,
          READY,
          HEARTBEAT,
          RUNTIME_STATUS,
          ENVIRONMENT_CONFIG,
          UPDATE,
          UPDATE_RESULT,
          ERROR,
          RELAY_RTC_SIGNAL,
          P2P_SIGNAL,
          IDE_LEASE,
          GRANT_UPDATE,
          GRANT_ACK -> true;
      default -> false;
    };
  }

  private ControlProtocolCodec() {}

  /** 解码一条裸 protobuf 消息并施加全部应用校验。 */
  public static Envelope decodeBinary(byte[] bytes) {
    requireMessageLength(bytes);
    try {
      return ControlProtocolValidator.validate(Envelope.parseFrom(bytes));
    } catch (InvalidProtocolBufferException error) {
      throw new ControlProtocolException("control message is not valid protobuf", error);
    }
  }

  /** 校验出站消息的语义合法性与序列化字节上限（不执行复制成帧）。 */
  public static void validateBinary(Envelope envelope) {
    ControlProtocolValidator.validate(envelope);
    int size = envelope.getSerializedSize();
    if (size == 0 || size > ControlFraming.MAX_MESSAGE_BYTES) {
      throw new ControlProtocolException(
          "control message length must be in 1.." + ControlFraming.MAX_MESSAGE_BYTES + " bytes");
    }
  }

  /** 校验后编码一条裸 protobuf 消息。 */
  public static byte[] encodeBinary(Envelope envelope) {
    validateBinary(envelope);
    return envelope.toByteArray();
  }

  /** 校验后编码为一条带四字节长度前缀的帧。 */
  public static byte[] encodeFrame(Envelope envelope) {
    return ControlFraming.frame(encodeBinary(envelope));
  }

  /** Read exactly one length-prefixed control envelope from an ordered byte stream. */
  public static Envelope readFrame(InputStream input) throws IOException {
    byte[] header = new byte[ControlFraming.PREFIX_BYTES];
    int headerBytesRead = input.readNBytes(header, 0, header.length);
    if (headerBytesRead == 0) {
      throw new EOFException();
    }
    if (headerBytesRead != header.length) {
      throw new EOFException("truncated control frame length prefix");
    }
    int length =
        (Byte.toUnsignedInt(header[0]) << 24)
            | (Byte.toUnsignedInt(header[1]) << 16)
            | (Byte.toUnsignedInt(header[2]) << 8)
            | Byte.toUnsignedInt(header[3]);
    if (length <= 0 || length > ControlFraming.MAX_MESSAGE_BYTES) {
      throw new ControlProtocolException("invalid control frame length");
    }
    byte[] payload = input.readNBytes(length);
    if (payload.length != length) {
      throw new EOFException("truncated control frame");
    }
    return decodeBinary(payload);
  }

  private static void requireMessageLength(byte[] bytes) {
    if (bytes == null || bytes.length == 0 || bytes.length > ControlFraming.MAX_MESSAGE_BYTES) {
      throw new ControlProtocolException(
          "control message length must be in 1.." + ControlFraming.MAX_MESSAGE_BYTES + " bytes");
    }
  }
}
