package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        Execution execution, UUID executionId, List<String> args, String invocationId) {
      return execute(execution, args, invocationId);
    }

    /**
     * Full dispatch entry. Plugin file transfers are rejected unless the operation overrides this;
     * other operations continue with the execution-scoped overload.
     */
    default ExecutionResult execute(
        Execution execution,
        List<String> args,
        String operationId,
        UUID executionId,
        PluginTransfer transfer,
        BooleanSupplier authorized) {
      return transfer == null
          ? execute(execution, executionId, args, operationId)
          : failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }

    /** Handles only receipt messages from an authenticated source daemon, without active lookup. */
    default ExecutionResult receipt(
        EnvironmentId source, UUID sourceExecutionId, UUID turnId, List<String> args) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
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
    var operation = operations.get(call.getOperation());
    if (operation == null) {
      return failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    var identity = call.getExecution();
    UUID executionId;
    UUID turnId;
    try {
      executionId = UUID.fromString(identity.getExecutionId());
      turnId = UUID.fromString(identity.getTurnId());
    } catch (IllegalArgumentException invalidIdentity) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var args = call.getArgsList();
    if (("env.exec".equals(call.getOperation()) || "env.cp".equals(call.getOperation()))
        && isReceipt(args)) {
      return operation.receipt(source, executionId, turnId, args);
    }
    var execution =
        executions
            .find(executionId)
            .filter(active -> active.turnId().equals(turnId))
            .filter(active -> Objects.equals(active.cwd(), identity.getCwd()))
            .filter(active -> source.value().equals(active.environment()))
            .orElse(null);
    if (execution == null) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    return operation.execute(
        execution,
        args,
        operationId,
        executionId,
        call.hasPluginTransfer() ? call.getPluginTransfer() : null,
        () -> executions.find(executionId).filter(execution::equals).isPresent());
  }

  private static boolean isReceipt(List<String> args) {
    return args.size() == 2 && "not-started".equals(args.getFirst());
  }

  static UUID operationId(List<String> args) {
    return args.size() == 2 ? parseId(args.get(1)) : null;
  }

  static UUID parseId(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equals(text) ? id : null;
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  static ExecutionResult invalid() {
    return failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  static ExecutionResult forbidden() {
    return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  static ExecutionResult unavailable() {
    return failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
  }

  static Map<String, String> ticketResult(Issued issued) {
    return Map.of(
        "ticketRef",
        issued.ticketRef(),
        "ticket",
        issued.ticket(),
        "targetEnvironmentId",
        issued.target().environmentId().toString(),
        "targetInstanceId",
        issued.target().instanceId().toString(),
        "targetGeneration",
        issued.target().generation().toString(),
        "targetPublicKey",
        issued.target().publicKey());
  }

  static ExecutionResult ticket(ObjectMapper json, Issued issued) {
    return issued == null ? unavailable() : success(json, ticketResult(issued));
  }

  static ExecutionResult outcome(ObjectMapper json, PostgresqlEnvOperationLedger.Operation op) {
    String state = op.outcome() == null ? "PENDING" : op.outcome();
    return success(
        json,
        op.exitCode() == null
            ? Map.of("status", state)
            : Map.of("status", state, "exitCode", op.exitCode()));
  }

  public static ExecutionResult failure(ExecutionErrorCode code) {
    return ExecutionResult.newBuilder().setErrorCode(code).build();
  }

  public static ExecutionResult success(ObjectMapper mapper, Object result) {
    return ExecutionResult.newBuilder().setResultJson(mapper.writeValueAsString(result)).build();
  }
}
