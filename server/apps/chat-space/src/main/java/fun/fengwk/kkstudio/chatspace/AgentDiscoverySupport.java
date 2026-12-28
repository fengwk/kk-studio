package fun.fengwk.kkstudio.chatspace;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

final class AgentDiscoverySupport {
  private AgentDiscoverySupport() {}

  static boolean hasPlacement(
      Execution execution, SpaceAccess access, ThreadWorkspaces workspaces) {
    return access
        .visiblePlacement(execution.actor(), execution.rootSession())
        .filter(
            placement ->
                execution.space().equals(placement.spaceId())
                    && execution.environment().equals(placement.environmentId()))
        .flatMap(placement -> workspaces.find(execution.rootThread()))
        .filter(
            directory ->
                execution.rootSession().equals(directory.sessionId())
                    && execution.environment().equals(directory.environmentId())
                    && execution.cwd().equals(directory.cwd()))
        .isPresent();
  }

  static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  static ExecutionResult forbidden() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }
}
