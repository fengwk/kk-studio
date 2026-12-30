package fun.fengwk.kkstudio.platform.environment.cluster;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.ClusterOwnerRoute;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentRuntimeStatusDTO;
import fun.fengwk.kkstudio.platform.environment.dto.EnvironmentUpdateStartDTO;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateConfiguration;
import fun.fengwk.kkstudio.platform.environment.update.EnvironmentUpdateService;

import java.io.IOException;
import java.time.Duration;

/**
 * Routes Environment runtime reads and managed updates to the current owner over typed node RPC.
 */
public class EnvironmentRuntimeRoutingService {

  private static final Duration RUNTIME_STATUS_TIMEOUT = Duration.ofSeconds(5);
  // Budget for a release probe plus owner admission, command dispatch and reply, not installation.
  private static final Duration START_UPDATE_TIMEOUT =
      EnvironmentUpdateConfiguration.RELEASE_FEED_TIMEOUT.plusSeconds(5);

  private final EnvironmentUpdateService local;
  private final EnvironmentOwnerRoutes routes;
  private final NodeRpc rpc;

  public EnvironmentRuntimeRoutingService(
      EnvironmentUpdateService local, EnvironmentOwnerRoutes routes, NodeRpc rpc) {
    this.local = local;
    this.routes = routes;
    this.rpc = rpc;
  }

  /** Read the owner runtime snapshot; a valid CONNECTING owner lease is sufficient. */
  public EnvironmentRuntimeStatusDTO runtimeStatus(EnvironmentId environmentId) {
    ClusterOwnerRoute route = requireRuntimeOwnerRoute(environmentId);
    if (route.local()) {
      return local.runtimeStatus(environmentId);
    }
    return call(route, EnvironmentNodeRpc.RUNTIME_STATUS, environmentId, RUNTIME_STATUS_TIMEOUT);
  }

  /** Start one managed update on the READY owner. */
  public EnvironmentUpdateStartDTO startUpdate(EnvironmentId environmentId) {
    ClusterOwnerRoute route = requireOwnerRoute(environmentId);
    if (route.local()) {
      return local.startUpdate(environmentId);
    }
    return call(route, EnvironmentNodeRpc.START_UPDATE, environmentId, START_UPDATE_TIMEOUT);
  }

  private <R> R call(
      ClusterOwnerRoute route,
      NodeRpc.Procedure<EnvironmentNodeRpc.EnvironmentRequest, R> procedure,
      EnvironmentId environmentId,
      Duration timeout) {
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Environment owner RPC must run outside a transaction scope");
    }
    try {
      return rpc.call(
          route.nodeInstanceId(),
          procedure,
          new EnvironmentNodeRpc.EnvironmentRequest(environmentId.value()),
          timeout);
    } catch (NodeRpc.Failure failure) {
      if (EnvironmentNodeRpc.START_UPDATE.equals(procedure)
          && (NodeRpc.INVALID_RESPONSE.equals(failure.code())
              || NodeRpc.RESPONSE_TOO_LARGE.equals(failure.code()))) {
        throw updateOutcomeUnknown(failure);
      }
      throw mapFailure(failure);
    } catch (IOException failure) {
      if (EnvironmentNodeRpc.START_UPDATE.equals(procedure)
          && failure instanceof NodeRpc.Unavailable unavailable
          && unavailable.admitted()) {
        throw updateOutcomeUnknown(unavailable);
      }
      throw DomainException.unavailable(
          "ENVIRONMENT_UNAVAILABLE", "environment owner is unavailable", failure);
    }
  }

  private static DomainException updateOutcomeUnknown(IOException cause) {
    return DomainException.unavailable(
        "ENVIRONMENT_UNAVAILABLE",
        "The update command may have been sent. Check the environment runtime status first.",
        cause);
  }

  private ClusterOwnerRoute requireRuntimeOwnerRoute(EnvironmentId environmentId) {
    return routes
        .runtimeRoute(environmentId)
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    "ENVIRONMENT_UNAVAILABLE", "environment has no current owner route"));
  }

  private ClusterOwnerRoute requireOwnerRoute(EnvironmentId environmentId) {
    return routes
        .route(environmentId)
        .orElseThrow(
            () ->
                DomainException.unavailable(
                    "ENVIRONMENT_UNAVAILABLE", "environment has no current READY owner route"));
  }

  private static RuntimeException mapFailure(NodeRpc.Failure failure) {
    if ("in_use".equals(failure.code())) {
      String detail = failure.getMessage();
      return DomainException.inUse(
          "environment", detail == null ? "environment runtime operation is busy" : detail);
    }
    if ("ENVIRONMENT_UNAVAILABLE".equals(failure.code())) {
      String detail = failure.getMessage();
      return DomainException.unavailable(
          "ENVIRONMENT_UNAVAILABLE",
          detail == null ? "environment runtime is unavailable" : detail);
    }
    return DomainException.unavailable(
        "ENVIRONMENT_UNAVAILABLE", "environment owner rejected the request");
  }
}
