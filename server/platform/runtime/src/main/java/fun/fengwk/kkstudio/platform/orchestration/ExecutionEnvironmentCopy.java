package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Registration;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Admission for cross-environment copies, including locally published copies. */
@Component
final class ExecutionEnvironmentCopy implements ExecutionOperations.Operation {
  private final PostgresqlEnvOperationLedger ledger;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final SpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;
  private final TransactionTemplate transactions;

  ExecutionEnvironmentCopy(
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
    this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  @Override
  public String name() {
    return "env.cp";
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
      case "publish-local" -> permitLocalPublish(execution, source, args);
      default -> ExecutionOperations.invalid();
    };
  }

  @Override
  public ExecutionResult receipt(
      EnvironmentId environment, Long source, Long turn, List<String> args) {
    Long id = ExecutionOperations.resolveOperationId(ledger, source, args);
    return id != null && ledger.notStarted(id, Kind.COPY, source, environment.value(), turn)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.forbidden();
  }

  private ExecutionResult start(Execution execution, Long source, List<String> args) {
    if (args.size() != 6) {
      return ExecutionOperations.invalid();
    }
    UUID key = Uuids.parseCanonicalOrNull(args.get(1));
    Long from = ExecutionOperations.parseId(args.get(2));
    Long to = ExecutionOperations.parseId(args.get(3));
    if (key == null || from == null || to == null || from.equals(to)) {
      return ExecutionOperations.invalid();
    }
    if (!canCopy(execution, from, to)) {
      return ExecutionOperations.forbidden();
    }
    String requestHash = ExecutionOperations.requestHash(json, "COPY", args);
    var existing = ledger.findByRequest(source, key).orElse(null);
    if (existing != null) {
      return ExecutionOperations.replay(
          json, ledger, existing, Kind.COPY, source, execution, requestHash);
    }
    var reader = registry.find(EnvironmentId.of(from)).orElse(null);
    var writer = registry.find(EnvironmentId.of(to)).orElse(null);
    var host = grants.readyDaemon(to);
    if (host == null
        || reader == null
        || writer == null
        || !reader.isReady(clock.instant())
        || !writer.isReady(clock.instant())) {
      return ExecutionOperations.unavailable();
    }
    String src = args.get(4);
    String dst = args.get(5);
    if (!DaemonWorkdirSyntax.isAbsolutePath(
            src, reader.readyMetadata().hostInfo().operatingSystem())
        || !DaemonWorkdirSyntax.isAbsolutePath(
            dst, writer.readyMetadata().hostInfo().operatingSystem())) {
      return ExecutionOperations.invalid();
    }
    Long local = execution.environment();
    Long turn = execution.controlId();
    PostgresqlEnvOperationLedger.Admission admission;
    try {
      admission =
          transactions.execute(
              tx -> {
                lockEndpoints(execution, from, to);
                return ledger.register(
                    new Registration(key, requestHash, source, local, turn, host, from));
              });
    } catch (DomainException denied) {
      return ExecutionOperations.forbidden();
    }
    if (admission == null) {
      return ExecutionOperations.forbidden();
    }
    if (!admission.created()) {
      return ExecutionOperations.replay(
          json, ledger, admission.operation(), Kind.COPY, source, execution, requestHash);
    }
    Long id = admission.operation().key().getOperationId();
    RelayGrants.Target read = null;
    RelayGrants.Target write = null;
    if (!from.equals(local)) {
      read = grants.issueCopyDaemon(from, new CopyScope(source, turn, id, "read", src, to));
      if (read == null) {
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        return ExecutionOperations.unavailable();
      }
    }
    if (!to.equals(local)) {
      write = grants.issueCopyDaemon(to, new CopyScope(source, turn, id, "upload", dst, from));
      if (write == null) {
        // Persist the rejection before grant cleanup, which can fail independently.
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        if (read != null) {
          grants.revokeOperation(read, source, id, "file");
        }
        return ExecutionOperations.unavailable();
      }
    }
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("operationId", id.toString());
    result.put("read", read);
    result.put("write", write);
    return ExecutionOperations.success(json, result);
  }

  private ExecutionResult status(Execution execution, Long source, List<String> args) {
    Long id = ExecutionOperations.resolveOperationId(ledger, source, args);
    if (id == null) {
      return ExecutionOperations.invalid();
    }
    var op =
        ledger
            .visible(id)
            .filter(
                candidate ->
                    candidate.matches(
                        Kind.COPY, source, execution.environment(), execution.controlId()))
            .orElse(null);
    if (op == null) {
      return ExecutionOperations.forbidden();
    }
    if (op.outcome() != null) {
      if (!op.host().equals(execution.environment())) {
        var writer = grants.readyDaemon(op.host());
        if (writer != null && writer.instanceId().equals(op.instance())) {
          grants.revokeOperation(op.host(), op.instance(), source, id, "file");
        }
      }
      if (!op.copyFrom().equals(execution.environment())) {
        var reader = grants.readyDaemon(op.copyFrom());
        if (reader != null) {
          grants.revokeOperation(reader.environmentId(), reader.instanceId(), source, id, "file");
        }
      }
    }
    return ExecutionOperations.outcome(json, op);
  }

  private ExecutionResult permitLocalPublish(Execution execution, Long source, List<String> args) {
    Long id = ExecutionOperations.operationId(args);
    if (id == null) {
      return ExecutionOperations.invalid();
    }
    // The initial read only locates the frozen endpoints for product locks. It grants nothing.
    var registered =
        ledger
            .find(id)
            .filter(
                op ->
                    op.matches(Kind.COPY, source, execution.environment(), execution.controlId())
                        && op.host().equals(execution.environment()))
            .orElse(null);
    if (registered == null) {
      return ExecutionOperations.forbidden();
    }
    try {
      boolean permitted =
          Boolean.TRUE.equals(
              transactions.execute(
                  tx -> {
                    lockEndpoints(execution, registered.copyFrom(), registered.host());
                    return ledger.canPublishLocal(id, registered);
                  }));
      // The authenticated publisher receives the decision after commit; the link is not a DB write.
      return permitted
          ? ExecutionOperations.success(json, Map.of("authorized", true))
          : ExecutionOperations.forbidden();
    } catch (DomainException denied) {
      return ExecutionOperations.forbidden();
    }
  }

  private void lockEndpoints(Execution execution, Long from, Long to) {
    access.lockUse(
        execution.actor(),
        execution.space(),
        List.of(new Asset(AssetKind.ENVIRONMENT, from), new Asset(AssetKind.ENVIRONMENT, to)),
        false);
  }

  private boolean canCopy(Execution execution, Long from, Long to) {
    return access.canUseEnv(execution.actor(), from, execution.space())
        && access.canUseEnv(execution.actor(), to, execution.space());
  }
}
