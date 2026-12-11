package fun.fengwk.kkstudio.web.daemon;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.mux.MuxException;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayBridge;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.web.daemon.RelayNodeClient.RtcTransport;

import java.io.IOException;
import java.util.UUID;

/** An authenticated node hop terminates here; the only onward OPEN is to a local Daemon. */
@Component
final class NodeRelayIngress {
  private final ClusterNodeRegistry nodes;
  private final RelayTarget destination;
  private final SystemSettingsSnapshot settings;

  NodeRelayIngress(
      NodeMuxConnections connections,
      ClusterNodeRegistry nodes,
      RelayTarget destination,
      SystemSettingsSnapshot settings) {
    this.nodes = nodes;
    this.destination = destination;
    this.settings = settings;
    connections.register(RelayNodeClient.TYPE, this::serve);
  }

  private void serve(UUID authenticatedPeer, NodeMuxConnections.Stream stream) throws IOException {
    var mux = stream.mux();
    var open = RelayNodeClient.decode(mux.parameters());
    var setup = open.setup();
    var environment = new EnvironmentId(setup.target().environmentId());
    if (nodes.route(environment).filter(ClusterOwnerRoute::local).isEmpty()) {
      mux.reset(MuxException.REFUSED_STREAM, RelayNodeClient.NOT_OWNER);
      return;
    }
    var stunUrls = open.rtc() ? settings.get().mux().stunUrls() : null;
    try (var opened = destination.open(setup, stunUrls)) {
      if (opened == null) {
        mux.reset(MuxException.REFUSED_STREAM, RelayNodeClient.NOT_OWNER);
        return;
      }
      // A downstream OPEN has now been sent; its failure must not become a route-refresh signal.
      RelayNodeClient.awaitAck(opened.stream());
      mux.acknowledge(new byte[0]);
      var admission = opened.rtcAdmission();
      if (admission == null) {
        RelayBridge.run(opened, mux);
        return;
      }
      try {
        var rtc =
            new RtcTransport(
                stream,
                false,
                (transport, offer) -> destination.offerRtc(admission, offer, transport::sendSignal),
                () -> destination.cancelRtc(admission));
        RelayBridge.run(opened, rtc);
      } finally {
        destination.cancelRtc(admission);
      }
    }
  }
}
