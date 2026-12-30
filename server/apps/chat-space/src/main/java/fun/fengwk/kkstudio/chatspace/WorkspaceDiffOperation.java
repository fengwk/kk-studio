package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;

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
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    var parsed = WorkspaceOperationArgs.diff(args, execution.rootThread());
    if (parsed == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    try {
      return workspaces
          .diff(execution, executionId, parsed.thread(), parsed.from(), parsed.to())
          .map(result -> ExecutionOperations.success(json, result))
          .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE));
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, args);
    }
  }
}
