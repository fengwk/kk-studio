package fun.fengwk.kkstudio.chatspace;

import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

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
  public final ExecutionResult execute(Execution execution, List<String> args) {
    return run(execution, args, () -> true);
  }

  @Override
  public final ExecutionResult execute(
      Execution execution,
      List<String> args,
      String operationId,
      Long executionId,
      PluginTransfer transfer,
      BooleanSupplier authorized) {
    if (transfer != null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    if (!authorized.getAsBoolean()) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    return run(execution, args, authorized);
  }

  protected abstract Object invoke(
      Execution execution, List<String> args, BooleanSupplier authorized) throws DomainException;

  private ExecutionResult run(Execution execution, List<String> args, BooleanSupplier authorized) {
    try {
      return ExecutionOperations.success(json, invoke(execution, args, authorized));
    } catch (DomainException failure) {
      ExecutionErrorCode code =
          switch (failure.code()) {
            case VALIDATION -> ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS;
            case NOT_FOUND, FORBIDDEN, UNAUTHORIZED -> ExecutionErrorCode.EXECUTION_FORBIDDEN;
            case UNAVAILABLE, UPSTREAM_FAILED -> ExecutionErrorCode.EXECUTION_UNAVAILABLE;
            default -> ExecutionErrorCode.EXECUTION_FAILED;
          };
      return ExecutionOperations.failure(code);
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
  }
}
