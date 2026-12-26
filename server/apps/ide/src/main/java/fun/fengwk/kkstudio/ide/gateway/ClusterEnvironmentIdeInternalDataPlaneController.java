package fun.fengwk.kkstudio.ide.gateway;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Receives typed owner-local IDE HTTP Mux streams and dispatches only to this node's data plane.
 */
@Slf4j
@Component
public class ClusterEnvironmentIdeInternalDataPlaneController {
  private final IdeGatewayDataPlane dataPlane;
  private final EnvironmentOwnerRoutes clusterNodeRegistry;
  private final NodeMuxConnections nodeMuxConnections;

  @Autowired
  public ClusterEnvironmentIdeInternalDataPlaneController(
      IdeGatewayDataPlane dataPlane,
      EnvironmentOwnerRoutes clusterNodeRegistry,
      NodeMuxConnections nodeMuxConnections) {
    this.dataPlane = Objects.requireNonNull(dataPlane, "dataPlane");
    this.clusterNodeRegistry = Objects.requireNonNull(clusterNodeRegistry, "clusterNodeRegistry");
    this.nodeMuxConnections = Objects.requireNonNull(nodeMuxConnections, "nodeMuxConnections");
  }

  @PostConstruct
  public void registerHandler() {
    nodeMuxConnections.register("ide-http", this::handle);
  }

  private void handle(UUID peer, NodeMuxConnections.Stream stream) throws IOException {
    IdeMuxHttpProtocol.Request metadata =
        IdeMuxHttpProtocol.decodeRequest(stream.mux().parameters());
    validateHeaders(metadata.headers());
    EnvironmentId envId = metadata.environmentId();
    if (clusterNodeRegistry.route(envId).filter(ClusterOwnerRoute::local).isEmpty()) {
      throw new IOException("IDE Mux request reached a node that is not the READY owner");
    }

    stream.mux().acknowledge(new byte[0]);

    IdeMuxHttpServletRequest request = new IdeMuxHttpServletRequest(metadata, stream.mux().input());
    IdeMuxHttpServletResponse response =
        new IdeMuxHttpServletResponse(new DataOutputStream(stream.mux().output()));
    Thread deadline = IdeMuxHttpDeadline.start(stream);
    try {
      dataPlane.handleInternalDataPlane(
          envId, metadata.viewId(), metadata.pathAndQuery(), request, response);
    } catch (Exception error) {
      log.info(
          "owner-local IDE HTTP callback failed; exception={}", error.getClass().getSimpleName());
      if (!response.isCommitted()) {
        response.setStatus(502);
      }
    } finally {
      try {
        request.drain();
        response.finish();
        if (request.bodyConsumed()) {
          stream.complete();
        }
      } finally {
        deadline.interrupt();
      }
    }
  }

  private static void validateHeaders(Map<String, List<String>> headers) throws IOException {
    for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
      String lower = entry.getKey().toLowerCase(Locale.ROOT);
      if (!IdeDataHeaderPolicy.isValidHeaderName(entry.getKey())
          || IdeDataHeaderPolicy.isHopByHop(lower)
          || (!"cookie".equals(lower)
              && ("origin".equals(lower)
                  || "authorization".equals(lower)
                  || "proxy-authorization".equals(lower)
                  || lower.startsWith("x-kk-cluster-")
                  || lower.startsWith("x-forwarded-")))
          || entry.getValue().isEmpty()) {
        throw new IOException("Unsafe IDE HTTP request metadata header");
      }
      for (String value : entry.getValue()) {
        if (!IdeDataHeaderPolicy.isValidHeaderValue(value)) {
          throw new IOException("Invalid IDE HTTP request metadata header value");
        }
      }
    }
  }
}
