package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;
import java.util.Map;

@Component
class WorkspaceMergeOperation implements ExecutionOperations.Operation {
  private final ChatSpaceWorkspaces workspaces;
  private final ChatSpaceMerges merges;
  private final ObjectMapper json;

  WorkspaceMergeOperation(
      ChatSpaceWorkspaces workspaces, ChatSpaceMerges merges, ObjectMapper json) {
    this.workspaces = workspaces;
    this.merges = merges;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.merge";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    var command = WorkspaceOperationArgs.merge(args);
    if (command == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (!workspaces.validExecutionScope(execution, executionId)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var merge =
        merges.start(
            execution.actor(),
            execution.space(),
            command.target(),
            command.key(),
            command.request(),
            () -> workspaces.requireExecutionScope(execution, executionId));
    return ExecutionOperations.success(json, Map.of("key", command.key(), "merge", merge));
  }
}
