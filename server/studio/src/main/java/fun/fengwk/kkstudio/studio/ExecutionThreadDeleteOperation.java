package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.account.CliConfirmations;
import fun.fengwk.kkstudio.platform.account.CliConfirmations.Action;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.Map;
import java.util.Set;

@Service
class ExecutionThreadDeleteOperation implements Operation {
  private final BranchDeletion deletion;
  private final CliConfirmations confirmations;
  private final ObjectMapper json;
  private final ExecutionTransactions transactions;

  ExecutionThreadDeleteOperation(
      BranchDeletion deletion,
      CliConfirmations confirmations,
      ObjectMapper json,
      ExecutionTransactions transactions) {
    this.transactions = transactions;
    this.deletion = deletion;
    this.confirmations = confirmations;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.delete";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest request) {
    Long actor = request.execution().actor();
    Long space = request.execution().space();
    if (actor == null || space == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Long thread;
    String token;
    try {
      var args = request.args();
      thread = DelegationFlags.thread(args);
      var flags =
          DelegationFlags.parse(args.subList(1, args.size()), Set.of(), Set.of("--confirmation"));
      token = flags.isEmpty() ? null : DelegationFlags.uuid(flags, "--confirmation").toString();
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    return transactions
        .write(request.authorized(), () -> execute(request, actor, space, thread, token))
        .orElseThrow(ExecutionThreadDeleteOperation::revoked);
  }

  private ExecutionResult execute(
      ExecutionRequest request, Long actor, Long space, Long thread, String token) {
    if (token == null) {
      var scope = deletion.preview(actor, space, thread);
      requireAuthorized(request);
      return ExecutionOperations.success(
          json, confirmations.request(action(request, thread, scope)));
    }
    deletion.delete(
        actor,
        space,
        thread,
        () -> requireAuthorized(request),
        scope -> confirmations.consume(action(request, thread, scope), token));
    return ExecutionOperations.success(json, Map.of("threadId", thread.toString()));
  }

  private Action action(ExecutionRequest request, Long thread, BranchDeletion.Scope scope) {
    return new Action(
        request.execution().actor(),
        request.executionId(),
        name(),
        thread,
        scope.name(),
        null,
        null,
        scope.lastBranch());
  }

  private void requireAuthorized(ExecutionRequest request) {
    if (!transactions.authorizedNow(request.authorized())) {
      throw revoked();
    }
  }

  private static DomainException revoked() {
    return DomainException.forbidden("EXECUTION_FORBIDDEN", "Execution is no longer authorized");
  }
}
