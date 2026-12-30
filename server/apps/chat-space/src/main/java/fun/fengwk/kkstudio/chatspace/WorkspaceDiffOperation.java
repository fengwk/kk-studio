package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

/** workspace.diff [THREAD_ID] --from ENTRY --to ENTRY; from/to are historical turn-end nodes. */
@Component
class WorkspaceDiffOperation implements ExecutionOperations.Operation {
  private final ExecutionWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceDiffOperation(ExecutionWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.diff";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var execution = input.execution();
    var args = input.args();
    var parsed = WorkspaceOperationArgs.diff(args, execution.rootThread());
    if (parsed == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    try {
      return workspaces
          .diff(execution, input.executionId(), parsed.thread(), parsed.from(), parsed.to())
          .map(result -> ExecutionOperations.success(json, result))
          .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE));
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, args);
    }
  }
}
