package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvExecLedger;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authorizes daemon-to-daemon Environment copy operations and tracks their remote receipt. */
@Component
final class ExecutionEnvironmentCopy implements ExecutionOperations.Operation {
  private final PostgresqlEnvExecLedger ledger;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final ChatSpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;

  ExecutionEnvironmentCopy(
      PostgresqlEnvExecLedger ledger,
      RelayGrants grants,
      ObjectMapper json,
      ChatSpaceAccess access,
      Clock clock,
      EnvironmentRegistry registry) {
    this.ledger = ledger;
    this.grants = grants;
    this.json = json;
    this.access = access;
    this.clock = clock;
    this.registry = registry;
  }

  @Override
  public String name() {
    return "env.cp";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return invalid();
  }

  @Override
  public ExecutionResult execute(
      Execution execution, UUID executionId, List<String> args, String invocationId) {
    if (args.isEmpty()) {
      return invalid();
    }
    return switch (args.getFirst()) {
      case "start" -> start(execution, executionId, args);
      case "status" -> status(execution, executionId, args);
      case "relocate" -> relocate(executionId, args);
      default -> invalid();
    };
  }

  @Override
  public ExecutionResult receipt(EnvironmentId source, UUID sourceExecutionId, List<String> args) {
    if (args.size() != 2
        || !(args.getFirst().equals("exit") || args.getFirst().equals("not-started"))) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    if (operationId == null) {
      return invalid();
    }
    boolean confirmed =
        args.getFirst().equals("exit")
            ? ledger.confirmExit(source.value(), sourceExecutionId, operationId)
            : ledger.confirmNotStarted(source.value(), sourceExecutionId, operationId);
    return confirmed
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  private ExecutionResult start(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 6) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID from = parseId(args.get(2));
    UUID to = parseId(args.get(3));
    String src = args.get(4);
    String dst = args.get(5);
    if (operationId == null || from == null || to == null || from.equals(to)) {
      return invalid();
    }
    UUID local = execution.environment();
    if (!access.canUseEnv(execution.actor(), from, execution.space())
        || !access.canUseEnv(execution.actor(), to, execution.space())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var source = registry.find(EnvironmentId.of(from)).orElse(null);
    var target = registry.find(EnvironmentId.of(to)).orElse(null);
    if (source == null
        || target == null
        || !source.isReady(clock.instant(), null)
        || !target.isReady(clock.instant(), null)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    try {
      if (!DaemonWorkdirSyntax.isAbsolutePath(
              src, source.readyMetadata().hostInfo().operatingSystem())
          || !DaemonWorkdirSyntax.isAbsolutePath(
              dst, target.readyMetadata().hostInfo().operatingSystem())) {
        return invalid();
      }
    } catch (IllegalArgumentException malformed) {
      return invalid();
    }
    UUID ledgerTarget = to.equals(local) ? from : to;
    if (!ledger.registerOperation(executionId, local, operationId, ledgerTarget)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    Map<String, Object> result = new LinkedHashMap<>();
    if (!from.equals(local)) {
      Issued read = issue(execution, executionId, operationId, "read", src, from, to);
      if (read == null) {
        ledger.confirmNotStarted(local, executionId, operationId);
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
      }
      result.put("readTicket", ticketResult(read));
    }
    if (!to.equals(local)) {
      Issued write = issue(execution, executionId, operationId, "upload", dst, to, from);
      if (write == null) {
        ledger.confirmNotStarted(local, executionId, operationId);
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
      }
      result.put("writeTicket", ticketResult(write));
    }
    if (result.isEmpty()) {
      ledger.confirmNotStarted(local, executionId, operationId);
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    return ExecutionOperations.success(json, result);
  }

  private Issued issue(
      Execution execution,
      UUID executionId,
      UUID operationId,
      String mode,
      String path,
      UUID endpoint,
      UUID otherEndpoint) {
    CopyScope scope =
        new CopyScope(
            executionId, execution.turnId(), operationId, mode, path, endpoint, otherEndpoint);
    return grants.issueCopyDaemon(executionId, endpoint, scope);
  }

  private ExecutionResult status(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 4) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID from = parseId(args.get(2));
    UUID to = parseId(args.get(3));
    if (operationId == null || from == null || to == null || from.equals(to)) {
      return invalid();
    }
    UUID local = execution.environment();
    UUID remote = to.equals(local) ? from : to;
    if (!ledger.isRegistered(operationId, executionId, local, remote)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    UUID otherEndpoint = remote.equals(from) ? to : from;
    Issued issued = issue(execution, executionId, operationId, "status", "", remote, otherEndpoint);
    return issued == null
        ? ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE)
        : ExecutionOperations.success(json, ticketResult(issued));
  }

  private ExecutionResult relocate(UUID executionId, List<String> args) {
    if (args.size() != 2) {
      return invalid();
    }
    Issued issued = grants.relocate(executionId, args.get(1), Operation.FILE);
    return issued == null
        ? ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE)
        : ExecutionOperations.success(json, ticketResult(issued));
  }

  private static Map<String, String> ticketResult(Issued issued) {
    return Map.of(
        "ticketRef", issued.ticketRef(),
        "ticket", issued.ticket(),
        "targetEnvironmentId", issued.target().environmentId().toString(),
        "targetInstanceId", issued.target().instanceId().toString(),
        "targetGeneration", issued.target().generation().toString(),
        "targetPublicKey", issued.target().publicKey());
  }

  private static UUID parseId(String text) {
    try {
      UUID id = UUID.fromString(text);
      return id.toString().equals(text) ? id : null;
    } catch (IllegalArgumentException | NullPointerException invalid) {
      return null;
    }
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }
}
