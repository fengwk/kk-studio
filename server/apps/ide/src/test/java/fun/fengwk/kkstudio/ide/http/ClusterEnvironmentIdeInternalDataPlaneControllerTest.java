package fun.fengwk.kkstudio.ide.http;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.ide.gateway.ClusterEnvironmentIdeInternalDataPlaneController;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayDataPlane;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.NodeMuxConnections;

class ClusterEnvironmentIdeInternalDataPlaneControllerTest {
  @Test
  void registersTypedHttpHandlerWithNodeMux() {
    ObjectProvider<IdeGatewayDataPlane> dataPlane = mock(ObjectProvider.class);
    ClusterNodeRegistry registry = mock(ClusterNodeRegistry.class);
    NodeMuxConnections connections = mock(NodeMuxConnections.class);
    ClusterEnvironmentIdeInternalDataPlaneController controller =
        new ClusterEnvironmentIdeInternalDataPlaneController(dataPlane, registry, connections);

    controller.registerHandler();

    verify(connections).register(eq("ide-http"), any(NodeMuxConnections.Incoming.class));
  }
}
