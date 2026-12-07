package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvExecLedger;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authorizes remote Environment exec operations and records their lifecycle in the exit ledger. */
@Component
final class ExecutionEnvironmentExec implements ExecutionOperations.Operation {
  private final PostgresqlEnvExecLedger ledger;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final ChatSpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;
  private final TransactionTemplate transactions;

  ExecutionEnvironmentExec(
      PostgresqlEnvExecLedger ledger,
      RelayGrants grants,
      ObjectMapper json,
      ChatSpaceAccess access,
      Clock clock,
      EnvironmentRegistry registry,
      PlatformTransactionManager transactionManager) {
    this.ledger = ledger;
    this.grants = grants;
    this.json = json;
    this.access = access;
    this.clock = clock;
    this.registry = registry;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  @Override
  public String name() {
    return "env.exec";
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
        || !("exit".equals(args.getFirst()) || "not-started".equals(args.getFirst()))) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    if (operationId == null) {
      return invalid();
    }
    boolean confirmed =
        "exit".equals(args.getFirst())
            ? ledger.confirmExit(source.value(), sourceExecutionId, operationId)
            : ledger.confirmNotStarted(source.value(), sourceExecutionId, operationId);
    return confirmed
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }

  private ExecutionResult start(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 4) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID targetId = parseId(args.get(2));
    String workdir = args.get(3);
    if (operationId == null || targetId == null) {
      return invalid();
    }
    if (targetId.equals(execution.environment())
        || !access.canUseEnv(execution.actor(), targetId, execution.space())) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var target = registry.find(EnvironmentId.of(targetId)).orElse(null);
    if (target == null || !target.isReady(clock.instant(), null)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    try {
      // Do not rewrite the input: OPEN must match the exact workdir on the ticket.
      DaemonWorkdirSyntax.requireAbsolute(
          workdir, target.readyMetadata().hostInfo().operatingSystem());
    } catch (IllegalArgumentException invalid) {
      return invalid();
    }
    if (!register(execution, executionId, operationId, targetId)) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ExecScope scope =
        new ExecScope(
            executionId, execution.turnId(), operationId, workdir, false, clock.millis() + 25_000L);
    Issued issued = grants.issueDaemon(executionId, targetId, scope);
    if (issued == null) {
      ledger.confirmNotStarted(execution.environment(), executionId, operationId);
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE);
    }
    return ExecutionOperations.success(json, ticketResult(issued));
  }

  private boolean register(Execution execution, UUID executionId, UUID operationId, UUID targetId) {
    return Boolean.TRUE.equals(
        transactions.execute(
            status -> {
              try {
                access.lockUse(
                    execution.actor(),
                    execution.space(),
                    List.of(new Asset(AssetKind.ENVIRONMENT, targetId)),
                    false);
              } catch (DomainException denied) {
                status.setRollbackOnly();
                return false;
              }
              return ledger.registerOperation(
                  executionId, execution.environment(), operationId, targetId);
            }));
  }

  private ExecutionResult status(Execution execution, UUID executionId, List<String> args) {
    if (args.size() != 3) {
      return invalid();
    }
    UUID operationId = parseId(args.get(1));
    UUID targetId = parseId(args.get(2));
    if (operationId == null || targetId == null || targetId.equals(execution.environment())) {
      return invalid();
    }
    boolean registered =
        ledger.isRegistered(operationId, executionId, execution.environment(), targetId);
    if (!registered) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    ExecScope scope = new ExecScope(executionId, execution.turnId(), operationId, "", true, 0L);
    Issued issued = grants.issueDaemon(executionId, targetId, scope);
    return issued == null
        ? ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_UNAVAILABLE)
        : ExecutionOperations.success(json, ticketResult(issued));
  }

  private ExecutionResult relocate(UUID executionId, List<String> args) {
    if (args.size() != 2) {
      return invalid();
    }
    Issued issued = grants.relocate(executionId, args.get(1), Operation.EXEC);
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
