package fun.fengwk.kkstudio.mux;

import java.io.IOException;

/** A wire-level termination, preserving the numeric code even for unknown peer codes. */
public final class MuxException extends IOException {
  public static final int NO_ERROR = 0,
      PROTOCOL_ERROR = 1,
      INTERNAL_ERROR = 2,
      FLOW_CONTROL_ERROR = 3,
      STREAM_CLOSED = 4,
      REFUSED_STREAM = 5,
      CANCEL = 6,
      UNAUTHORIZED = 7,
      UNSUPPORTED_STREAM_TYPE = 8,
      TOO_MANY_STREAMS = 9,
      TIMEOUT = 10,
      UNAVAILABLE = 11;

  private final int code;

  MuxException(int code, String reason) {
    super(reason);
    this.code = code;
  }

  /** Raw unsigned 32-bit wire code. */
  public int code() {
    return code;
  }
}
