package fun.fengwk.kkstudio.platform.environment.cluster;

import org.springframework.context.annotation.Import;

/** Imported by the server host to install Environment owner routing and node RPC handlers. */
@Import({
  EnvironmentHostPreparationAdapter.class,
  EnvironmentHostPreparationRoutingService.class,
  EnvironmentHostWorkspaceAdapter.class,
  EnvironmentHostWorkspaceRoutingService.class,
  EnvironmentHostWorkspaceRpcHandler.class,
  EnvironmentNodeRpcHandler.class,
  EnvironmentRuntimeRoutingService.class
})
public class EnvironmentClusterConfiguration {}
