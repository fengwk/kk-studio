package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;
import java.util.UUID;

/** workspace.checkpoint --thread UUID --entry UUID */
@Component
class WorkspaceCheckpointOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceCheckpointOperation(ChatSpaceWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.checkpoint";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, UUID executionId, List<String> args, String invocationId) {
    var parsed = WorkspaceOperationArgs.checkpoint(args);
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
    if (!workspaces.hasTurnEndsOnPath(target, parsed.entry())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    return ExecutionOperations.success(json, workspaces.checkpointOf(target, parsed.entry()));
  }
}
