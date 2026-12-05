package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One admission boundary for execution-scoped CLI operations. Handlers receive trusted scope. */
@Component
public class ExecutionOperations implements ExecutionCallHandler {
  /** Register a Spring bean per operation. The handler validates its own argument contract. */
  public interface Operation {
    String name();

    ExecutionResult execute(Execution execution, List<String> args);

    default ExecutionResult execute(Execution execution, List<String> args, String operationId) {
      return execute(execution, args);
    }

    default ExecutionResult execute(
        Execution execution,
        List<String> args,
        String operationId,
        UUID executionId,
        PluginTransfer transfer,
        BooleanSupplier authorized) {
      return transfer == null
          ? execute(execution, args, operationId)
          : failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
  }

  private final ExecutionLookup executions;
  private final Map<String, Operation> operations;

  public ExecutionOperations(ExecutionLookup executions, List<Operation> handlers) {
    this.executions = executions;
    var byName = new HashMap<String, Operation>();
    for (var handler : handlers) {
      if (byName.putIfAbsent(handler.name(), handler) != null) {
        throw new IllegalArgumentException("duplicate execution operation: " + handler.name());
      }
    }
    this.operations = Map.copyOf(byName);
  }

  @Override
  public ExecutionResult handle(EnvironmentId source, ExecutionCall call) {
    return handle(source, null, call);
  }

  @Override
  public ExecutionResult handle(EnvironmentId source, String operationId, ExecutionCall call) {
    var identity = call.getExecution();
    UUID executionId = UUID.fromString(identity.getExecutionId());
    var execution =
        executions
            .find(executionId)
            .filter(active -> active.turnId().equals(UUID.fromString(identity.getTurnId())))
            .filter(active -> source.value().equals(active.environment()))
            .orElse(null);
    if (execution == null) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var operation = operations.get(call.getOperation());
    return operation == null
        ? failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE)
        : operation.execute(
            execution,
            call.getArgsList(),
            operationId,
            executionId,
            call.hasPluginTransfer() ? call.getPluginTransfer() : null,
            () -> executions.find(executionId).filter(execution::equals).isPresent());
  }

  public static ExecutionResult failure(ExecutionErrorCode code) {
    return ExecutionResult.newBuilder().setErrorCode(code).build();
  }

  public static ExecutionResult success(ObjectMapper mapper, Object result) {
    return ExecutionResult.newBuilder().setResultJson(mapper.writeValueAsString(result)).build();
  }
}
