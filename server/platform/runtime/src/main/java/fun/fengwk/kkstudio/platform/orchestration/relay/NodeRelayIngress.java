package fun.fengwk.kkstudio.platform.orchestration.relay;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

import java.io.IOException;
import java.util.UUID;

/** An authenticated node hop terminates here; the only onward OPEN is to a local Daemon. */
final class NodeRelayIngress {
  private final EnvironmentOwnerRoutes nodes;
  private final RelayTarget destination;

  NodeRelayIngress(
      NodeMuxConnections connections, EnvironmentOwnerRoutes nodes, RelayTarget destination) {
    this.nodes = nodes;
    this.destination = destination;
    connections.register(RelayNodeClient.TYPE, this::serve);
  }

  private void serve(UUID authenticatedPeer, NodeMuxConnections.Stream stream) throws IOException {
    var mux = stream.mux();
    byte[] parameters = mux.parameters();
    var admissionOpen = RelayNodeClient.decodeAdmission(parameters);
    serveAdmission(admissionOpen.admission(), mux);
  }

  private void serveAdmission(RelayTarget.RelayAdmission admission, MuxStream mux)
      throws IOException {
    var environment = new EnvironmentId(admission.environmentId());
    if (nodes.route(environment).filter(ClusterOwnerRoute::local).isEmpty()) {
      mux.reset(MuxException.REFUSED_STREAM, RelayNodeClient.NOT_OWNER);
      return;
    }
    var result = destination.openAcknowledged(admission);
    if (result.failure() != null) {
      switch (result.failure()) {
        case TARGET_CHANGED -> mux.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
        case TARGET_UNAVAILABLE -> mux.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        case UNAUTHORIZED -> mux.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
      }
      return;
    }
    try (result) {
      mux.acknowledge(new byte[0]);
      RelayBridge.run(result, mux);
    }
  }
}
