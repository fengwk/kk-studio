package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

@Component
class WorkspaceRebuildOperation implements ExecutionOperations.Operation {
  private final ExecutionWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceRebuildOperation(ExecutionWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.rebuild";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var execution = input.execution();
    var executionId = input.executionId();
    var command = WorkspaceOperationArgs.rebuild(input.args());
    if (command == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    var result =
        command.confirmation() == null
            ? workspaces.preview(execution, executionId, command.thread())
            : workspaces.rebuild(execution, executionId, command.thread(), command.confirmation());
    return result
        .map(value -> ExecutionOperations.success(json, value))
        .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
  }
}
