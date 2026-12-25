package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.mockito.Mockito.mock;

import org.springframework.beans.factory.ObjectProvider;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

/** Test wiring for the production Environment RPC handlers. */
public final class EnvironmentNodeRpcAssertions {
  private EnvironmentNodeRpcAssertions() {}

  public static void registerDaemonGrantHandlers(
      NodeRpc rpc,
      EnvironmentOwnerRoutes nodes,
      ObjectProvider<EnvironmentDaemonServer> daemonServer) {
    new EnvironmentNodeRpcHandler(
        rpc,
        mock(EnvironmentUpdateService.class),
        nodes,
        daemonServer,
        mock(EnvironmentHostRoutes.class),
        mock(EnvironmentHostPreparationAdapter.class));
  }
}
