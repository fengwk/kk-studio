package fun.fengwk.kkstudio.platform.environment.cluster;

import static org.mockito.Mockito.mock;

import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

/** Test wiring for the production Environment RPC handlers. */
public final class EnvironmentNodeRpcAssertions {
  private EnvironmentNodeRpcAssertions() {}

  public static void registerRuntimeHandlers(
      NodeRpc rpc, EnvironmentOwnerRoutes nodes, EnvironmentUpdateService updates) {
    registerHandlers(rpc, nodes, mock(EnvironmentDaemonServer.class), updates);
  }

  public static void registerDaemonGrantHandlers(
      NodeRpc rpc, EnvironmentOwnerRoutes nodes, EnvironmentDaemonServer daemonServer) {
    registerHandlers(rpc, nodes, daemonServer, mock(EnvironmentUpdateService.class));
  }

  private static void registerHandlers(
      NodeRpc rpc,
      EnvironmentOwnerRoutes nodes,
      EnvironmentDaemonServer daemonServer,
      EnvironmentUpdateService updates) {
    new EnvironmentNodeRpcHandler(
        rpc,
        updates,
        nodes,
        daemonServer,
        mock(EnvironmentHostRoutes.class),
        mock(EnvironmentHostPreparationAdapter.class));
  }
}
