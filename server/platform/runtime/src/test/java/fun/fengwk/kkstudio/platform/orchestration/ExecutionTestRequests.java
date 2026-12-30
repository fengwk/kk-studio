package fun.fengwk.kkstudio.platform.orchestration;

import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.List;

final class ExecutionTestRequests {
  private ExecutionTestRequests() {}

  static ExecutionRequest admitted(Execution execution, List<String> args) {
    return new ExecutionRequest(
        execution, OrchestrationTestIds.nextId(), args, null, null, () -> true);
  }
}
