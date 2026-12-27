package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace.Change;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;
import java.util.UUID;

/** workspace.diff --thread UUID --from UUID --to UUID; from/to are historical turn-end nodes. */
@Component
class WorkspaceDiffOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceDiffOperation(ChatSpaceWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  record Response(
      String fromCommit, String toCommit, List<Change> changes) {}

  @Override
  public String name() {
    return "workspace.diff";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, UUID executionId, List<String> args, String invocationId) {
    var parsed = WorkspaceOperationArgs.diff(args);
    if (parsed == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (!workspaces.validExecutionScope(execution, executionId)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var target = workspaces.findForExecution(execution, parsed.thread());
    if (target == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    if (!workspaces.hasTurnEndsOnPath(target, parsed.from(), parsed.to())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    String fromCommit = workspaces.commitFor(target, parsed.from()).orElse(null);
    String toCommit = workspaces.commitFor(target, parsed.to()).orElse(null);
    if (fromCommit == null || toCommit == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    try {
      List<Change> changes = workspaces.diffCommits(target, fromCommit, toCommit);
      return ExecutionOperations.success(
          json, new Response(fromCommit, toCommit, changes));
    } catch (DomainException unavailable) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
  }
}
