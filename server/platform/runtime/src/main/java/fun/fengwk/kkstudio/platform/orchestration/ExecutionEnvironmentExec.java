package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Registration;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authorizes new exec scopes; only the target host can prove exit of an admitted scope. */
@Component
final class ExecutionEnvironmentExec implements ExecutionOperations.Operation {
  private final PostgresqlEnvOperationLedger ledger;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final SpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;
  private final TransactionTemplate transactions;

  ExecutionEnvironmentExec(
      PostgresqlEnvOperationLedger ledger,
      RelayGrants grants,
      ObjectMapper json,
      SpaceAccess access,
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
    return ExecutionOperations.invalid();
  }

  @Override
  public ExecutionResult execute(
      Execution execution, Long source, List<String> args, String invocationId) {
    if (args.isEmpty()) {
      return ExecutionOperations.invalid();
    }
    return switch (args.getFirst()) {
      case "start" -> start(execution, source, args);
      case "status" -> status(execution, source, args);
      default -> ExecutionOperations.invalid();
    };
  }

  @Override
  public ExecutionResult receipt(
      EnvironmentId environment, Long source, Long turn, List<String> args) {
    Long id = ExecutionOperations.resolveOperationId(ledger, source, args);
    return id != null && ledger.notStarted(id, Kind.EXEC, source, environment.value(), turn)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.forbidden();
  }

  private ExecutionResult start(Execution execution, Long source, List<String> args) {
    if (args.size() != 4) {
      return ExecutionOperations.invalid();
    }
    UUID key = Uuids.parseCanonicalOrNull(args.get(1));
    Long target = ExecutionOperations.parseId(args.get(2));
    String workdir = args.get(3);
    if (key == null || target == null) {
      return ExecutionOperations.invalid();
    }
    if (target.equals(execution.environment())
        || !access.canUseEnv(execution.actor(), target, execution.space())) {
      return ExecutionOperations.forbidden();
    }
    String requestHash = ExecutionOperations.requestHash(json, "EXEC", args);
    var existing = ledger.findByRequest(source, key).orElse(null);
    if (existing != null) {
      return ExecutionOperations.replay(
          json, ledger, existing, Kind.EXEC, source, execution, requestHash);
    }
    var metadata = registry.find(EnvironmentId.of(target)).orElse(null);
    var host = grants.readyDaemon(target);
    if (host == null || metadata == null || !metadata.isReady(clock.instant())) {
      return ExecutionOperations.unavailable();
    }
    try {
      DaemonWorkdirSyntax.requireAbsolute(
          workdir, metadata.readyMetadata().hostInfo().operatingSystem());
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.invalid();
    }
    PostgresqlEnvOperationLedger.Admission admission;
    try {
      admission =
          transactions.execute(
              tx -> {
                access.lockUse(
                    execution.actor(),
                    execution.space(),
                    List.of(new Asset(AssetKind.ENVIRONMENT, target)),
                    false);
                return ledger.register(
                    new Registration(
                        key,
                        requestHash,
                        source,
                        execution.environment(),
                        execution.controlId(),
                        host,
                        null));
              });
    } catch (DomainException denied) {
      return ExecutionOperations.forbidden();
    }
    if (admission == null) {
      return ExecutionOperations.forbidden();
    }
    if (!admission.created()) {
      return ExecutionOperations.replay(
          json, ledger, admission.operation(), Kind.EXEC, source, execution, requestHash);
    }
    Long id = admission.operation().key().getOperationId();
    var issued = grants.issueExec(source, target, id, workdir);
    if (issued == null) {
      ledger.notStarted(id, Kind.EXEC, source, execution.environment(), execution.controlId());
      return ExecutionOperations.unavailable();
    }
    return ExecutionOperations.success(
        json, Map.of("operationId", id.toString(), "target", issued));
  }

  private ExecutionResult status(Execution execution, Long source, List<String> args) {
    Long id = ExecutionOperations.resolveOperationId(ledger, source, args);
    if (id == null) {
      return ExecutionOperations.invalid();
    }
    var operation =
        ledger
            .visible(id)
            .filter(
                op -> op.matches(Kind.EXEC, source, execution.environment(), execution.controlId()))
            .orElse(null);
    if (operation == null) {
      return ExecutionOperations.forbidden();
    }
    if (operation.outcome() != null) {
      var target = grants.readyDaemon(operation.host());
      if (target != null && target.instanceId().equals(operation.instance())) {
        grants.revokeOperation(operation.host(), operation.instance(), source, id, "exec");
      }
    }
    return ExecutionOperations.outcome(json, operation);
  }
}
