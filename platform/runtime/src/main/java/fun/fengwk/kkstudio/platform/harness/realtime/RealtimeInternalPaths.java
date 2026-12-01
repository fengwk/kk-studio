package fun.fengwk.kkstudio.platform.harness.realtime;

import java.util.UUID;

/** Realtime 内部载荷回拉路径契约。 */
public final class RealtimeInternalPaths {

  /** 内部 realtime oversize payload 回拉前缀。 */
  public static final String INTERNAL_REALTIME_PREFIX = "/internal/events/payloads";

  private RealtimeInternalPaths() {}

  /** origin 短期 buffer 的 payload 回拉路径；只接受 canonical UUID。 */
  public static String realtimePayloadPath(UUID payloadId) {
    return INTERNAL_REALTIME_PREFIX + "/" + payloadId;
  }
}
