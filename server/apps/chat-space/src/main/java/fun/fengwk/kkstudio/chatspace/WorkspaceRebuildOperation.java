package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;

@Component
class WorkspaceRebuildOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceRebuildOperation(ChatSpaceWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.rebuild";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    var command = WorkspaceOperationArgs.rebuild(args);
    if (command == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (!workspaces.validExecutionScope(execution, executionId)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Runnable authorize = () -> workspaces.requireExecutionScope(execution, executionId);
    if (command.confirmation() == null) {
      return ExecutionOperations.success(
          json,
          workspaces.preview(execution.actor(), execution.space(), command.thread(), authorize));
    }
    return ExecutionOperations.success(
        json,
        workspaces.rebuild(
            execution.actor(),
            execution.space(),
            command.thread(),
            command.confirmation(),
            authorize));
  }
}
