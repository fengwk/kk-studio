package fun.fengwk.kkstudio.studio;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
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
  private final TransactionTemplate reads;

  ExecutionThreadDeleteOperation(
      BranchDeletion deletion,
      CliConfirmations confirmations,
      ObjectMapper json,
      PlatformTransactionManager manager) {
    this.reads = ExecutionTransactions.snapshot(manager);
    this.deletion = deletion;
    this.confirmations = confirmations;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.delete";
  }

  @Override
  @Transactional(isolation = Isolation.READ_COMMITTED)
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
    ExecutionResult result;
    if (token == null) {
      var scope = deletion.preview(actor, space, thread);
      requireAuthorized(request);
      result =
          ExecutionOperations.success(json, confirmations.request(action(request, thread, scope)));
    } else {
      deletion.delete(
          actor,
          space,
          thread,
          () -> requireAuthorized(request),
          scope -> confirmations.consume(action(request, thread, scope), token));
      result = ExecutionOperations.success(json, Map.of("threadId", thread.toString()));
    }
    requireAuthorized(request);
    return result;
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
    if (!Boolean.TRUE.equals(reads.execute(status -> request.authorized().getAsBoolean()))) {
      throw DomainException.forbidden("EXECUTION_FORBIDDEN", "Execution is no longer authorized");
    }
  }
}
