package fun.fengwk.kkstudio.chatspace;

import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** Shared strict failure mapping for explicit delegation CLI operations. */
public abstract class ChatSpaceDelegationOperation implements ExecutionOperations.Operation {
  protected final ChatSpaceDelegationService delegations;
  private final ObjectMapper json;

  protected ChatSpaceDelegationOperation(
      ChatSpaceDelegationService delegations, ObjectMapper json) {
    this.delegations = Objects.requireNonNull(delegations);
    this.json = Objects.requireNonNull(json);
  }

  @Override
  public final ExecutionResult execute(ExecutionRequest input) {
    var authorized = input.authorized();
    if (!authorized.getAsBoolean()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    return run(input.execution(), input.args(), authorized);
  }

  protected abstract Object invoke(
      Execution execution, List<String> args, BooleanSupplier authorized) throws DomainException;

  private ExecutionResult run(Execution execution, List<String> args, BooleanSupplier authorized) {
    try {
      return ExecutionOperations.success(json, invoke(execution, args, authorized));
    } catch (DomainException failure) {
      return ExecutionOperations.businessFailure(failure, args);
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
  }
}
