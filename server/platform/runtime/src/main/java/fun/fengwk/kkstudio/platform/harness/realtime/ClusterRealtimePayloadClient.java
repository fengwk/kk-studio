package fun.fengwk.kkstudio.platform.harness.realtime;

import fun.fengwk.kkstudio.harness.api.realtime.RealtimePayloadUnavailableException;
import fun.fengwk.kkstudio.harness.spi.RealtimePayloadFetcher;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/** Bounded NodeRpc client for fetching canonical oversize realtime event payloads. */
public final class ClusterRealtimePayloadClient implements RealtimePayloadFetcher {

  /** Keep the synchronous RPC short enough not to stall the realtime LISTEN delivery path. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(2);

  private final NodeRpc rpc;

  public ClusterRealtimePayloadClient(NodeRpc rpc) {
    this.rpc = Objects.requireNonNull(rpc, "rpc");
  }

  /**
   * Fetch one exact canonical event; failures become explicit unavailability and are never retried.
   */
  @Override
  public String fetch(UUID originNodeId, UUID threadId, UUID payloadId) {
    Objects.requireNonNull(originNodeId, "originNodeId");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(payloadId, "payloadId");
    try {
      RealtimePayloadRpc.Response response =
          rpc.call(
              originNodeId,
              RealtimePayloadRpc.FETCH,
              new RealtimePayloadRpc.Request(payloadId),
              REQUEST_TIMEOUT);
      return response.canonicalJson();
    } catch (NodeRpc.Failure failure) {
      if ("not_found".equals(failure.code())) {
        throw new RealtimePayloadUnavailableException("realtime payload was not found", failure);
      }
      throw new RealtimePayloadUnavailableException(
          "realtime payload origin rejected the request", failure);
    } catch (NodeRpc.Unavailable failure) {
      throw new RealtimePayloadUnavailableException(
          "realtime payload origin is unavailable", failure);
    } catch (IOException failure) {
      throw new RealtimePayloadUnavailableException("realtime payload request failed", failure);
    }
  }
}
