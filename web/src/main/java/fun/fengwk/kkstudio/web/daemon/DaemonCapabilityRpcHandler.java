package fun.fengwk.kkstudio.web.daemon;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.cluster.DaemonCapabilityRpc;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayConnections;

/** Serves capability checks against the exact local Daemon connection generation. */
@Component
public final class DaemonCapabilityRpcHandler {

  public DaemonCapabilityRpcHandler(NodeRpc nodeRpc, RelayConnections relayConnections) {
    nodeRpc.register(
        DaemonCapabilityRpc.SUPPORTS,
        (peer, request) ->
            new DaemonCapabilityRpc.Response(
                relayConnections.supports(request.daemon(), request.capability())));
  }
}
