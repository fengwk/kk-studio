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
  public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(2);

  private final NodeRpc rpc;
  private final Duration requestTimeout;

  public ClusterRealtimePayloadClient(NodeRpc rpc) {
    this(rpc, DEFAULT_REQUEST_TIMEOUT);
  }

  ClusterRealtimePayloadClient(NodeRpc rpc, Duration requestTimeout) {
    this.rpc = Objects.requireNonNull(rpc, "rpc");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    if (requestTimeout.isZero() || requestTimeout.isNegative()) {
      throw new IllegalArgumentException("requestTimeout must be positive");
    }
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
              requestTimeout);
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
