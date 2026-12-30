package fun.fengwk.kkstudio.chatspace;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.util.List;

/** workspace.inspect [THREAD_ID] */
@Component
class WorkspaceInspectOperation implements ExecutionOperations.Operation {
  private final ExecutionWorkspaces workspaces;
  private final ObjectMapper json;

  WorkspaceInspectOperation(ExecutionWorkspaces workspaces, ObjectMapper json) {
    this.workspaces = workspaces;
    this.json = json;
  }

  @Override
  public String name() {
    return "workspace.inspect";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return execute(execution, null, args, null);
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long executionId, List<String> args, String invocationId) {
    Long threadId = WorkspaceOperationArgs.inspect(args, execution.rootThread());
    if (threadId == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    try {
      return ExecutionOperations.success(
          json, workspaces.inspect(execution, executionId, threadId));
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, args);
    }
  }
}
