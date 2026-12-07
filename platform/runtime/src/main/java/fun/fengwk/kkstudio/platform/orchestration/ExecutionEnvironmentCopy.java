package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.cluster.RelayGrants;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Registration;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup.Execution;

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
  private final ChatSpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;
  private final TransactionTemplate transactions;

  ExecutionEnvironmentCopy(
      PostgresqlEnvOperationLedger ledger,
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
    return "env.cp";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    return ExecutionOperations.invalid();
  }

  @Override
  public ExecutionResult execute(
      Execution execution, UUID source, List<String> args, String invocationId) {
    if (args.isEmpty()) {
      return ExecutionOperations.invalid();
    }
    return switch (args.getFirst()) {
      case "start" -> start(execution, source, args);
      case "status" -> lookup(execution, source, args, false);
      case "publish-local" -> lookup(execution, source, args, true);
      case "relocate" -> args.size() == 2
          ? ExecutionOperations.ticket(json, grants.relocate(source, args.get(1), Operation.FILE))
          : ExecutionOperations.invalid();
      default -> ExecutionOperations.invalid();
    };
  }

  @Override
  public ExecutionResult receipt(
      EnvironmentId environment, UUID source, UUID turn, List<String> args) {
    UUID id = ExecutionOperations.operationId(args);
    return id != null && ledger.notStarted(id, Kind.COPY, source, environment.value(), turn)
        ? ExecutionOperations.success(json, Map.of("confirmed", true))
        : ExecutionOperations.forbidden();
  }

  private ExecutionResult start(Execution execution, UUID source, List<String> args) {
    if (args.size() != 6) {
      return ExecutionOperations.invalid();
    }
    UUID id = ExecutionOperations.parseId(args.get(1));
    UUID from = ExecutionOperations.parseId(args.get(2));
    UUID to = ExecutionOperations.parseId(args.get(3));
    if (id == null || from == null || to == null || from.equals(to)) {
      return ExecutionOperations.invalid();
    }
    if (!canCopy(execution, from, to)) {
      return ExecutionOperations.forbidden();
    }
    var reader = registry.find(EnvironmentId.of(from)).orElse(null);
    var writer = registry.find(EnvironmentId.of(to)).orElse(null);
    var host = grants.readyDaemon(to);
    if (host == null
        || reader == null
        || writer == null
        || !reader.isReady(clock.instant(), null)
        || !writer.isReady(clock.instant(), null)) {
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
    UUID local = execution.environment();
    UUID turn = execution.turnId();
    try {
      if (!Boolean.TRUE.equals(
          transactions.execute(
              tx -> {
                access.lockUse(
                    execution.actor(),
                    execution.space(),
                    List.of(
                        new Asset(AssetKind.ENVIRONMENT, from),
                        new Asset(AssetKind.ENVIRONMENT, to)),
                    false);
                return ledger.register(new Registration(id, source, local, turn, host, from));
              }))) {
        return ExecutionOperations.forbidden();
      }
    } catch (DomainException denied) {
      return ExecutionOperations.forbidden();
    }
    Map<String, Object> result = new LinkedHashMap<>();
    if (!from.equals(local)) {
      var read =
          grants.issueCopyDaemon(
              source, from, new CopyScope(source, turn, id, "read", src, from, to));
      if (read == null) {
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        return ExecutionOperations.unavailable();
      }
      result.put("readTicket", ExecutionOperations.ticketResult(read));
    }
    if (!to.equals(local)) {
      var upload =
          grants.issueCopyDaemon(
              source, to, new CopyScope(source, turn, id, "upload", dst, to, from));
      if (upload == null) {
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        return ExecutionOperations.unavailable();
      }
      result.put("writeTicket", ExecutionOperations.ticketResult(upload));
    }
    return ExecutionOperations.success(json, result);
  }

  private ExecutionResult lookup(
      Execution execution, UUID source, List<String> args, boolean publish) {
    UUID id = ExecutionOperations.operationId(args);
    if (id == null) {
      return ExecutionOperations.invalid();
    }
    var op =
        (publish ? ledger.authorized(id) : ledger.visible(id))
            .filter(
                candidate ->
                    candidate.matches(
                            Kind.COPY, source, execution.environment(), execution.turnId())
                        && canCopy(execution, candidate.copyFrom(), candidate.host()))
            .orElse(null);
    if (op == null) {
      return ExecutionOperations.forbidden();
    }
    if (publish) {
      var host = grants.readyDaemon(op.host());
      return op.host().equals(execution.environment())
              && host != null
              && host.instanceId().equals(op.instance())
          ? ExecutionOperations.success(json, Map.of("authorized", true))
          : ExecutionOperations.forbidden();
    }
    return ExecutionOperations.outcome(json, op);
  }

  private boolean canCopy(Execution execution, UUID from, UUID to) {
    return access.canUseEnv(execution.actor(), from, execution.space())
        && access.canUseEnv(execution.actor(), to, execution.space());
  }
}
