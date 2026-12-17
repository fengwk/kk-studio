package fun.fengwk.kkstudio.platform.harness.realtime;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadLimits;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** Typed, bounded NodeRpc contract for fetching a buffered realtime event by opaque payload id. */
public final class RealtimePayloadRpc {

  /** The event JSON is encoded as a string so the origin returns the exact canonical bytes. */
  public static final NodeRpc.Procedure<Request, Response> FETCH =
      new NodeRpc.Procedure<>(
          "realtime.payload.fetch",
          Request.class,
          Response.class,
          64,
          2 * RealtimePayloadLimits.MAX_EVENT_BYTES + 256);

  private RealtimePayloadRpc() {}

  public record Request(UUID payloadId) {
    public Request {
      Objects.requireNonNull(payloadId, "payloadId");
    }
  }

  public record Response(String canonicalJson) {
    public Response {
      Objects.requireNonNull(canonicalJson, "canonicalJson");
      if (canonicalJson.getBytes(StandardCharsets.UTF_8).length
          > RealtimePayloadLimits.MAX_EVENT_BYTES) {
        throw new IllegalArgumentException("realtime payload exceeds event byte limit");
      }
    }
  }
}
