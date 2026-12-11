package fun.fengwk.kkstudio.web.daemon;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.mux.MuxStream;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;

import java.io.IOException;
import java.util.UUID;

/** An authenticated node hop terminates here; the only onward OPEN is to a local Daemon. */
@Component
final class NodeRelayIngress {
  private final ClusterNodeRegistry nodes;
  private final RelayTarget destination;

  NodeRelayIngress(
      NodeMuxConnections connections, ClusterNodeRegistry nodes, RelayTarget destination) {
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
    var result = destination.openRelay(admission);
    if (result.failure() != null) {
      switch (result.failure()) {
        case TARGET_CHANGED -> mux.reset(MuxException.REFUSED_STREAM, "TARGET_CHANGED");
        case TARGET_UNAVAILABLE -> mux.reset(MuxException.REFUSED_STREAM, "TARGET_UNAVAILABLE");
        case UNAUTHORIZED -> mux.reset(MuxException.UNAUTHORIZED, "UNAUTHORIZED");
      }
      return;
    }
    try (result) {
      RelayNodeClient.awaitAck(result.stream());
      mux.acknowledge(new byte[0]);
      RelayBridge.run(result, mux);
    }
  }
}
