package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Rejection.FORBIDDEN;
import static fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Rejection.INVALID;
import static fun.fengwk.kkstudio.platform.orchestration.EnvironmentExecutionService.Rejection.UNAVAILABLE;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonWorkdirSyntax;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTypes.CopyScope;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentRegistry;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess.Asset;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.AssetKind;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Admission;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Operation;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger.Registration;
import fun.fengwk.kkstudio.platform.orchestration.RelayGrants.Target;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

/** Admission and exit evidence for operations authorized by a source execution. */
@Service
final class EnvironmentExecutionService {
  private static final Logger log = LoggerFactory.getLogger(EnvironmentExecutionService.class);

  record Endpoint(Long environment, String path) {}

  record Reference(Long id, UUID requestKey) {}

  sealed interface Result {}

  enum Rejection implements Result {
    INVALID,
    FORBIDDEN,
    UNAVAILABLE
  }

  record ExecGrant(Long id, Target target) implements Result {}

  record CopyGrants(Long id, Target read, Target write) implements Result {}

  record Status(Long id, String outcome, Long exitCode) implements Result {
    Status(Operation op) {
      this(op.key().getOperationId(), op.outcome(), op.exitCode());
    }
  }

  private final PostgresqlEnvOperationLedger ledger;
  private final RelayGrants grants;
  private final ObjectMapper json;
  private final SpaceAccess access;
  private final Clock clock;
  private final EnvironmentRegistry registry;
  private final TransactionTemplate execTransactions;
  private final TransactionTemplate copyTransactions;

  EnvironmentExecutionService(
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
    execTransactions = new TransactionTemplate(transactionManager);
    copyTransactions = new TransactionTemplate(transactionManager);
    copyTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** As in Registration, a copy has an additional reader; the target owns the receipt. */
  Result start(Execution execution, Long source, UUID key, Endpoint copyFrom, Endpoint target) {
    Long from = copyFrom == null ? null : copyFrom.environment();
    Long to = target.environment();
    Long local = execution.environment();
    Long turn = execution.controlId();
    if (to.equals(from)) {
      return INVALID;
    }
    if (from == null
        ? to.equals(local)
        : !access.canUseEnv(execution.actor(), from, execution.space())) {
      return FORBIDDEN;
    }
    if (!access.canUseEnv(execution.actor(), to, execution.space())) {
      return FORBIDDEN;
    }
    Kind kind = copyFrom == null ? Kind.EXEC : Kind.COPY;
    var paths =
        copyFrom == null
            ? List.of(to.toString(), target.path())
            : List.of(from.toString(), to.toString(), copyFrom.path(), target.path());
    String hash = Sha256.hex(json.writeValueAsBytes(List.of(kind.name(), paths)));
    var existing = ledger.findByRequest(source, key).orElse(null);
    if (existing != null) {
      return replay(existing, kind, source, execution, hash);
    }

    var reader = from == null ? null : registry.find(EnvironmentId.of(from)).orElse(null);
    var writer = registry.find(EnvironmentId.of(to)).orElse(null);
    var host = grants.readyDaemon(to);
    if (host == null
        || writer == null
        || (from != null && (reader == null || !reader.isReady(clock.instant())))
        || !writer.isReady(clock.instant())) {
      return UNAVAILABLE;
    }
    var os = writer.readyMetadata().hostInfo().operatingSystem();
    if (copyFrom == null) {
      try {
        DaemonWorkdirSyntax.requireAbsolute(target.path(), os);
      } catch (IllegalArgumentException invalid) {
        return INVALID;
      }
    } else if (!DaemonWorkdirSyntax.isAbsolutePath(
            copyFrom.path(), reader.readyMetadata().hostInfo().operatingSystem())
        || !DaemonWorkdirSyntax.isAbsolutePath(target.path(), os)) {
      return INVALID;
    }

    var transactions = kind == Kind.COPY ? copyTransactions : execTransactions;
    Admission admission;
    try {
      admission =
          transactions.execute(
              tx -> {
                lockEndpoints(execution, from, to);
                return ledger.register(
                    new Registration(key, hash, source, local, turn, host, from));
              });
    } catch (DomainException denied) {
      return FORBIDDEN;
    }
    if (admission == null) {
      return FORBIDDEN;
    }
    if (!admission.created()) {
      return replay(admission.operation(), kind, source, execution, hash);
    }

    // Only the creator issues grants, after the registration transaction has committed.
    Long id = admission.operation().key().getOperationId();
    if (copyFrom != null) {
      return issueCopy(source, local, turn, id, copyFrom, target);
    }
    var issued = grants.issueExec(source, to, id, target.path());
    if (issued == null) {
      ledger.notStarted(id, Kind.EXEC, source, local, turn);
      return UNAVAILABLE;
    }
    return new ExecGrant(id, issued);
  }

  private Result issueCopy(
      Long source, Long local, Long turn, Long id, Endpoint reader, Endpoint writer) {
    Long from = reader.environment();
    Long to = writer.environment();
    Target read = null;
    Target write = null;
    if (!from.equals(local)) {
      read =
          grants.issueCopyDaemon(from, new CopyScope(source, turn, id, "read", reader.path(), to));
      if (read == null) {
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        return UNAVAILABLE;
      }
    }
    if (!to.equals(local)) {
      write =
          grants.issueCopyDaemon(
              to, new CopyScope(source, turn, id, "upload", writer.path(), from));
      if (write == null) {
        // Persist the rejection before grant cleanup, which can fail independently.
        ledger.notStarted(id, Kind.COPY, source, local, turn);
        if (read != null) {
          grants.revokeOperation(read, source, id, "file");
        }
        return UNAVAILABLE;
      }
    }
    return new CopyGrants(id, read, write);
  }

  private Result replay(Operation op, Kind kind, Long source, Execution execution, String hash) {
    if (!op.matches(kind, source, execution.environment(), execution.controlId())
        || !hash.equals(op.requestHash())) {
      return INVALID;
    }
    return ledger.visible(op.key().getOperationId()).<Result>map(Status::new).orElse(FORBIDDEN);
  }

  private Long resolve(Long source, Reference reference) {
    return reference.id() != null
        ? reference.id()
        : ledger
            .findByRequest(source, reference.requestKey())
            .map(op -> op.key().getOperationId())
            .orElse(null);
  }

  boolean notStarted(
      Kind kind, Long source, EnvironmentId environment, Long turn, Reference reference) {
    Long id = resolve(source, reference);
    return id != null && ledger.notStarted(id, kind, source, environment.value(), turn);
  }

  Result status(Kind kind, Execution execution, Long source, Reference reference) {
    Long id = resolve(source, reference);
    if (id == null) {
      return INVALID;
    }
    Long local = execution.environment();
    var op =
        ledger
            .visible(id)
            .filter(candidate -> candidate.matches(kind, source, local, execution.controlId()))
            .orElse(null);
    if (op == null) {
      return FORBIDDEN;
    }
    if (op.outcome() != null) {
      if (kind == Kind.EXEC || !op.host().equals(local)) {
        revokeTerminalGrant(op, op.host());
      }
      if (kind == Kind.COPY && !op.copyFrom().equals(local)) {
        revokeTerminalGrant(op, op.copyFrom());
      }
    }
    return new Status(op);
  }

  private void revokeTerminalGrant(Operation op, Long environment) {
    var key = op.key();
    try {
      var daemon = grants.readyDaemon(environment);
      if (daemon == null
          || (environment.equals(op.host()) && !daemon.instanceId().equals(op.instance()))) {
        return;
      }
      grants.revokeOperation(
          environment,
          daemon.instanceId(),
          key.getSourceExecutionId(),
          key.getOperationId(),
          key.getKind() == Kind.EXEC ? "exec" : "file");
    } catch (RuntimeException failure) {
      // RelayGrants retains failed routes for reconciliation; the receipt is already final.
      log.warn(
          "Terminal grant revocation failed operationId={} environmentId={} reason={}",
          key.getOperationId(),
          environment,
          failure instanceof DomainException domain
              ? domain.reason()
              : failure.getClass().getSimpleName());
    }
  }

  boolean permitLocalPublish(Execution execution, Long source, Long id) {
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
      return false;
    }
    try {
      // The authenticated publisher receives the decision after commit, before writing the link.
      return Boolean.TRUE.equals(
          copyTransactions.execute(
              tx -> {
                lockEndpoints(execution, registered.copyFrom(), registered.host());
                return ledger.canPublishLocal(id, registered);
              }));
    } catch (DomainException denied) {
      return false;
    }
  }

  private void lockEndpoints(Execution execution, Long from, Long to) {
    var target = new Asset(AssetKind.ENVIRONMENT, to);
    var endpoints =
        from == null ? List.of(target) : List.of(new Asset(AssetKind.ENVIRONMENT, from), target);
    access.lockUse(execution.actor(), execution.space(), endpoints, false);
  }
}
