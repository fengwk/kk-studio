package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.Map;
import java.util.Set;

@Component
final class ExecutionThreadRenameOperation implements Operation {
  private final ExecutionTransactions transactions;
  private final ObjectMapper json;

  ExecutionThreadRenameOperation(ExecutionTransactions transactions, ObjectMapper json) {
    this.transactions = transactions;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.rename";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest request) {
    var scope =
        transactions.directory(
            request.execution(), request.execution().space(), request.authorized());
    if (scope.isEmpty()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ChatSpaceDirectory.Rename command;
    try {
      var args = request.args();
      Long thread = DelegationFlags.thread(args);
      var flags =
          DelegationFlags.parse(
              args.subList(1, args.size()), Set.of("--name", "--expect-name"), Set.of());
      command =
          new ChatSpaceDirectory.Rename(
              thread,
              DelegationFlags.text(flags, "--name"),
              DelegationFlags.text(flags, "--expect-name"));
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    return scope
        .get()
        .renameBranch(
            command, id -> ExecutionOperations.success(json, Map.of("threadId", id.toString())))
        .orElseGet(() -> ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN));
  }
}
