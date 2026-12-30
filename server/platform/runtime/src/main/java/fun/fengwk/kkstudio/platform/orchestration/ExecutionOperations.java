package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.common.json.StrictJson;
import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.ManualCompactionAvailability.DisabledReason;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCallOperations;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.protocol.PluginTransfer;
import fun.fengwk.kkstudio.platform.daemon.server.ExecutionCallHandler;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.CopyGrants;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.ExecGrant;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Reference;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Rejection;
import fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Status;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One admission boundary for execution-scoped CLI operations. Handlers receive trusted scope. */
@Component
public class ExecutionOperations implements ExecutionCallHandler {
  /** Admitted execution and live authorization check for the exact same generation. */
  public record ExecutionRequest(
      Execution execution,
      Long executionId,
      List<String> args,
      @Nullable String invocationId,
      @Nullable PluginTransfer transfer,
      BooleanSupplier authorized) {
    public ExecutionRequest {
      Objects.requireNonNull(execution);
      if (executionId == null || executionId <= 0) {
        throw new IllegalArgumentException("executionId must be positive");
      }
      Objects.requireNonNull(args);
      Objects.requireNonNull(authorized);
    }
  }

  /** Register a Spring bean per operation. The handler validates its own argument contract. */
  public interface Operation {
    String name();

    ExecutionResult execute(ExecutionRequest request);

    /** Handles only receipt messages from an authenticated source daemon, without active lookup. */
    default ExecutionResult receipt(
        EnvironmentId source, Long sourceExecutionId, Long controlId, List<String> args) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
  }

  private static final String CHECK_STATE =
      "The current state does not allow this command. Check it again.";
  private static final String CHECK_RECEIPT =
      "The result could not be confirmed. Check the current state before resending.";

  private final AgentShareService agents;
  private final ExecutionLookup executions;
  private final Map<String, Operation> operations;

  public ExecutionOperations(
      AgentShareService agents, ExecutionLookup executions, List<Operation> handlers) {
    this.agents = agents;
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
    String name = call.getOperation();
    boolean capabilities = "cli.capabilities".equals(name);
    var operation = operations.get(name);
    if (!capabilities && operation == null) {
      return failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    var identity = call.getExecution();
    Long executionId = identity.getExecutionId();
    Long controlId = identity.getControlId();
    if (executionId <= 0 || controlId <= 0) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var args = call.getArgsList();
    if (("env.exec".equals(name) || "env.cp".equals(name)) && isReceipt(args)) {
      return call.hasPluginTransfer()
          ? invalid()
          : operation.receipt(source, executionId, controlId, args);
    }
    var execution =
        executions
            .find(executionId)
            .filter(active -> active.controlId().equals(controlId))
            .filter(active -> Objects.equals(active.cwd(), identity.getCwd()))
            .filter(active -> source.value().equals(active.environment()))
            .orElse(null);
    if (execution == null || execution.actor() == null || execution.agent() == null) {
      return failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    if (call.hasPluginTransfer() && !"mcp.call".equals(name)) {
      return invalid();
    }
    var permissions = permissions(execution);
    if (permissions.isEmpty()) {
      return forbidden();
    }
    if (capabilities) {
      if (!args.isEmpty()) {
        return invalid();
      }
      // Daemon-local commands also need grants, even without a server-side handler.
      var allowed =
          ExecutionCallOperations.publicOperations().stream()
              .filter(op -> permits(permissions, op))
              .sorted()
              .toList();
      return ExecutionResult.newBuilder()
          .setResultJson(
              StrictJson.standard().write(Map.of("operations", allowed), "CLI capabilities"))
          .build();
    }
    if (!permits(permissions, name)) {
      return forbidden();
    }
    try {
      return operation.execute(
          new ExecutionRequest(
              execution,
              executionId,
              args,
              operationId,
              call.hasPluginTransfer() ? call.getPluginTransfer() : null,
              () ->
                  executions
                      .find(executionId)
                      .filter(execution::equals)
                      .filter(current -> permits(permissions(current), name))
                      .isPresent()));
    } catch (DomainException rejected) {
      return businessFailure(rejected, args);
    }
  }

  private List<String> permissions(Execution execution) {
    return agents.effectiveCliPermissions(execution.actor(), execution.agent(), true);
  }

  private static boolean permits(List<String> permissions, String name) {
    return ExecutionCallOperations.requiredPermissions(name)
        .map(permissions::containsAll)
        .orElse(false);
  }

  private static boolean isReceipt(List<String> args) {
    return args.size() == 2 && "not-started".equals(args.getFirst());
  }

  static Long operationId(List<String> args) {
    return args.size() == 2 ? parseId(args.get(1)) : null;
  }

  static Long parseId(String value) {
    try {
      return DecimalLongs.parsePositive(value, "id");
    } catch (IllegalArgumentException invalid) {
      return null;
    }
  }

  static Reference operationReference(List<String> args) {
    if (args.size() != 2) {
      return null;
    }
    Long id = parseId(args.get(1));
    if (id != null) {
      return new Reference(id, null);
    }
    UUID key = Uuids.parseCanonicalOrNull(args.get(1));
    return key == null ? null : new Reference(null, key);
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

  static ExecutionResult environmentResult(
      ObjectMapper json, EnvironmentExecutionService.Result result) {
    return switch (result) {
      case Rejection rejection -> switch (rejection) {
        case INVALID -> invalid();
        case FORBIDDEN -> forbidden();
        case UNAVAILABLE -> unavailable();
      };
      case ExecGrant grant -> success(
          json, Map.of("operationId", grant.id().toString(), "target", grant.target()));
      case CopyGrants grants -> {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("operationId", grants.id().toString());
        fields.put("read", grants.read());
        fields.put("write", grants.write());
        yield success(json, fields);
      }
      case Status status -> {
        String state = status.outcome() == null ? "PENDING" : status.outcome();
        String id = status.id().toString();
        yield success(
            json,
            status.exitCode() == null
                ? Map.of("operationId", id, "status", state)
                : Map.of("operationId", id, "status", state, "exitCode", status.exitCode()));
      }
    };
  }

  public static ExecutionResult failure(ExecutionErrorCode code) {
    return ExecutionResult.newBuilder().setErrorCode(code).build();
  }

  /**
   * Uses resultJson for public business diagnostics without extending the protobuf envelope. Never
   * serialize the exception message, details, resource, or cause to the execution caller.
   */
  public static ExecutionResult businessFailure(DomainException error, List<String> args) {
    return switch (error.code()) {
      case NOT_FOUND, FORBIDDEN, UNAUTHORIZED -> forbidden();
      case VALIDATION -> invalid();
      case CONFLICT -> conflict(error, args);
      case VERSION_CONFLICT, DUPLICATE, IN_USE -> diagnostic(
          error.code().name(), "NOT_STARTED", CHECK_STATE, args);
      case UNAVAILABLE -> diagnostic(
          unavailableCode(error.reason()), "UNKNOWN", CHECK_RECEIPT, args);
      case UPSTREAM_FAILED -> diagnostic("UPSTREAM_FAILED", "UNKNOWN", CHECK_RECEIPT, args);
      case INTERNAL -> failure(ExecutionErrorCode.EXECUTION_FAILED);
    };
  }

  private static ExecutionResult conflict(DomainException error, List<String> args) {
    String reason = error.reason();
    return switch (reason) {
      case "MANUAL_COMPACTION_UNAVAILABLE" -> {
        var fields =
            diagnosticFields(
                reason, "NOT_STARTED", "Manual compaction is unavailable for this thread", args);
        for (var disabled : DisabledReason.values()) {
          if (disabled.name().equals(error.getMessage())) {
            fields.put("disabledReason", disabled.name());
            break;
          }
        }
        yield encodeDiagnostic(fields);
      }
      case "TURN_HEAD_CHANGED" -> diagnostic(
          "HEAD_CHANGED",
          "NOT_STARTED",
          "The thread history head changed. Run kk-cli thread status again.",
          args);
      case "TURN_BUSY", "THREAD_OPERATION_CONFLICT", "WORKSPACE_THREAD_BUSY" -> diagnostic(
          reason, "NOT_STARTED", "The target is busy. Check its current status.", args);
      case "TURN_TARGET_INACTIVE" -> diagnostic(
          reason,
          "NOT_STARTED",
          "The target execution is no longer active. Run kk-cli thread status again.",
          args);
      case "IDEMPOTENCY_KEY_REUSED", "STOP_REQUEST_ID_REUSED" -> diagnostic(
          reason,
          "NOT_STARTED",
          "The key belongs to a different request. Check the original request.",
          args);
      case "CREATION_IN_PROGRESS",
          "CREATION_LEASE_LOST",
          "DELEGATION_COMMAND_MISSING" -> diagnostic(
          reason,
          "UNKNOWN",
          "The original result could not be confirmed. Check it before resending.",
          args);
      case "CREATION_ABORTED" -> diagnostic(
          reason, "FAILED", "The original creation was aborted.", args);
      case "WORKSPACE_CONFIRMATION_REQUIRED", "TRASH_CONFIRMATION_REQUIRED" -> diagnostic(
          reason, "NOT_STARTED", "Preview the operation and confirm the current scope.", args);
      case "ASSET_OWNER_CHANGED",
          "CWD_PROBE_FAILED",
          "DIRECTORY_ANCHOR_CHANGED",
          "DIRECTORY_CHANGED",
          "ENVIRONMENT_OFFLINE",
          "GROUP_CYCLE",
          "GROUP_NOT_EMPTY",
          "INVALID_TURN_END",
          "DELEGATION_CONCURRENCY_EXCEEDED",
          "DELEGATION_LIMIT_EXCEEDED",
          "EXIT_ABANDON_NOT_APPLICABLE",
          "APPROVAL_DECISION_MISMATCH",
          "APPROVAL_NOT_APPLICABLE",
          "INPUT_SUBMISSION_MISMATCH",
          "INPUT_SUBMISSION_NOT_APPLICABLE",
          "LOCAL_APPROVAL_ALREADY_DECIDED",
          "LOCAL_APPROVAL_NOT_ACTIVE",
          "LOCAL_QUESTION_ALREADY_ANSWERED",
          "LOCAL_QUESTION_NOT_ACTIVE",
          "LOCAL_ANSWER_REQUEST_LIMIT",
          "SCHEDULE_DELETED",
          "SCHEDULE_TARGET_CHANGED",
          "SESSION_DELETION_SCOPE",
          "SESSION_SCHEDULE_TARGET",
          "STALE_VERSION",
          "THREAD_NAME_CONFLICT",
          "TURN_AUTHORIZATION_CHANGED",
          "TURN_PLACEMENT_CHANGED",
          "TURN_SELECTION_CHANGED",
          "WORKSPACE_COMMIT_UNAVAILABLE",
          "WORKSPACE_MERGE_UNSUPPORTED",
          "WORKSPACE_NOT_INVALIDATED",
          "WORKSPACE_PLACEMENT_CHANGED",
          "WORKSPACE_REBUILD_NOT_MANAGED" -> diagnostic(reason, "NOT_STARTED", CHECK_STATE, args);
        // Unreviewed reasons may come from a later phase. Do not claim they prove non-execution.
      default -> diagnostic("CONFLICT", "UNKNOWN", CHECK_RECEIPT, args);
    };
  }

  private static String unavailableCode(String reason) {
    return switch (reason) {
      case "ENVIRONMENT_OFFLINE",
          "HOST_PREPARATION_UNAVAILABLE",
          "WORKSPACE_GIT_UNAVAILABLE",
          "WORKSPACE_UNAVAILABLE" -> reason;
      default -> "UNAVAILABLE";
    };
  }

  /** Encodes an explicit business outcome. Callers supply only public codes and messages. */
  public static ExecutionResult diagnostic(
      String code, String outcome, String message, List<String> args) {
    return encodeDiagnostic(diagnosticFields(code, outcome, message, args));
  }

  private static Map<String, String> diagnosticFields(
      String code, String outcome, String message, List<String> args) {
    Map<String, String> fields =
        new HashMap<>(Map.of("code", code, "outcome", outcome, "message", message));
    // Only inspect option names (after the optional subject), never values such as message or
    // confirmation.
    for (int i = args.size() % 2; i + 1 < args.size(); i += 2) {
      if ("--key".equals(args.get(i))) {
        UUID key = Uuids.parseCanonicalOrNull(args.get(i + 1));
        if (key != null) {
          fields.put("key", key.toString());
        }
        break;
      }
    }
    return fields;
  }

  private static ExecutionResult encodeDiagnostic(Map<String, String> fields) {
    return ExecutionResult.newBuilder()
        .setResultJson(StrictJson.standard().write(fields, "execution diagnostic"))
        .build();
  }

  public static ExecutionResult success(ObjectMapper mapper, Object result) {
    return ExecutionResult.newBuilder().setResultJson(mapper.writeValueAsString(result)).build();
  }
}
