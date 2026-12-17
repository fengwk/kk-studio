package fun.fengwk.kkstudio.web.events;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadBuffer;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimePayloadRpc;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** Registers the owner-side realtime payload lookup on the authenticated node RPC channel. */
@Component
public final class RealtimePayloadRpcHandler {

  private final RealtimePayloadBuffer payloadBuffer;

  public RealtimePayloadRpcHandler(NodeRpc rpc, RealtimePayloadBuffer payloadBuffer) {
    this.payloadBuffer = Objects.requireNonNull(payloadBuffer, "payloadBuffer");
    Objects.requireNonNull(rpc, "rpc").register(RealtimePayloadRpc.FETCH, this::fetch);
  }

  /** Returns only a still-live payload; missing, expired, and evicted ids share one failure. */
  public RealtimePayloadRpc.Response fetch(UUID peerNodeId, RealtimePayloadRpc.Request request)
      throws IOException {
    Objects.requireNonNull(peerNodeId, "peerNodeId");
    Objects.requireNonNull(request, "request");
    RealtimePayloadBuffer.Payload payload =
        payloadBuffer
            .get(request.payloadId())
            .orElseThrow(() -> new NodeRpc.Failure("not_found", "realtime payload is unavailable"));
    return new RealtimePayloadRpc.Response(payload.canonicalJson());
  }
}
