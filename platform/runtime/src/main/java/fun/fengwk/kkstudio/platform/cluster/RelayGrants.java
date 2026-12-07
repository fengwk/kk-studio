package fun.fengwk.kkstudio.platform.cluster;

import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.daemon.protocol.EnvOperationKey.Kind;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserFileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.CopyScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.ExecScope;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.FileIntent;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Source;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlEnvOperationLedger;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionLookup;
import fun.fengwk.kkstudio.platform.storage.service.TempCreationBindingHash;

import java.time.Clock;
import java.util.UUID;

/**
 * Node-local ticket authority. Route and access decisions are derived from current Studio facts.
 */
@Component
@Slf4j
public final class RelayGrants {
  private final JdbcClient jdbc;
  private final Clock clock;
  private final ChatSpaceAccess access;
  private final ExecutionLookup executions;
  private final RelayTickets tickets;
  private final TempRelayAuthorization temp;
  private final PostgresqlEnvOperationLedger operationLedger;

  public RelayGrants(
      JdbcClient jdbc,
      ChatSpaceAccess access,
      ExecutionLookup executions,
      Clock clock,
      TempRelayAuthorization temp,
      PostgresqlEnvOperationLedger operationLedger) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.access = access;
    this.executions = executions;
    this.tickets = new RelayTickets(clock);
    this.temp = temp;
    this.operationLedger = operationLedger;
  }

  public Issued issueBrowser(
      BrowserSource source, UUID space, UUID target, String key, BrowserFileIntent browserFile) {
    FileIntent file;
    if (browserFile.receiptId() != null) {
      file = new FileIntent(null, null, null, null, browserFile.receiptId());
      target = temp.authorizeRead(source.userId(), space, browserFile.receiptId()).environmentId();
    } else {
      String createRequestHash =
          browserFile.createKey() == null
              ? null
              : TempCreationBindingHash.sha256(source.userId(), space, browserFile.createKey());
      file =
          new FileIntent(
              browserFile.operationId(),
              browserFile.cwd(),
              browserFile.sessionId(),
              createRequestHash,
              null);
      if (!access.canUseEnv(source.userId(), target, space)) {
        throw DomainException.forbidden(
            "TEMP_RELAY_DENIED", "Temp relay is not allowed for this target");
      }
    }
    Daemon peer = requireReadyDaemon(target);
    if (file.receiptId() == null) {
      temp.authorizeUpload(
          source.userId(),
          space,
          peer,
          file.cwd(),
          file.sessionId(),
          file.createRequestHash(),
          file.operationId());
    }
    return tickets.issue(source, source.userId(), space, key, peer, Operation.FILE, file);
  }

  /**
   * On the source owner, resolve a verified original execution (never accept Actor or space from
   * Go).
   */
  public Issued issueDaemon(UUID executionId, UUID targetId, ExecScope scope) {
    var execution = executions.find(executionId).orElse(null);
    if (execution == null
        || !scope.executionId().equals(executionId)
        || !scope.turnId().equals(execution.turnId())) {
      return null;
    }
    Daemon source = readyDaemon(execution.environment());
    if (source == null) {
      return null;
    }
    return issueDaemon(executionId, source, targetId, scope);
  }

  /** Issues a scoped EXEC ticket only for a live execution and its current authenticated Daemon. */
  public Issued issueDaemon(UUID executionId, Daemon source, UUID targetId, ExecScope scope) {
    var execution = executions.find(executionId).orElse(null);
    if (execution == null
        || !scope.executionId().equals(executionId)
        || !scope.turnId().equals(execution.turnId())
        || !source.environmentId().equals(execution.environment())
        || !source.equals(readyDaemon(source.environmentId()))
        || source.environmentId().equals(targetId)
        || !access.canUseEnv(execution.actor(), targetId, execution.space())) {
      return null;
    }
    Daemon target = readyDaemon(targetId);
    if (target == null || !execRegistered(scope, source.environmentId(), target)) {
      return null;
    }
    Issued issued =
        tickets.issueExec(
            new DaemonSource(source, executionId),
            execution.actor(),
            execution.space(),
            source.publicKey(),
            target,
            scope);
    reportIssued(source, target, Operation.EXEC);
    return issued;
  }

  public Issued issueCopyDaemon(UUID executionId, UUID targetId, CopyScope scope) {
    var execution = executions.find(executionId).orElse(null);
    if (execution == null
        || !scope.executionId().equals(executionId)
        || !scope.turnId().equals(execution.turnId())
        || !access.canUseEnv(execution.actor(), targetId, execution.space())
        || !access.canUseEnv(execution.actor(), scope.otherEndpointId(), execution.space())) {
      return null;
    }
    Daemon source = readyDaemon(execution.environment());
    Daemon target = readyDaemon(targetId);
    if (source == null
        || target == null
        || !copyRegistered(scope, execution.environment(), target)) {
      return null;
    }
    Issued issued =
        tickets.issueCopy(
            new DaemonSource(source, executionId),
            execution.actor(),
            execution.space(),
            source.publicKey(),
            target,
            scope);
    reportIssued(source, target, Operation.FILE);
    return issued;
  }

  private static void reportIssued(Daemon source, Daemon target, Operation operation) {
    log.debug(
        "Daemon relay ticket issued source={} target={} operation={}",
        source.environmentId(),
        target.environmentId(),
        operation);
  }

  public boolean allowCopy(CopyScope scope, UUID actor, UUID space, Daemon target) {
    return isCurrent(target)
        && target.environmentId().equals(scope.endpointId())
        && readyDaemon(scope.otherEndpointId()) != null
        && access.canUseEnv(actor, target.environmentId(), space)
        && access.canUseEnv(actor, scope.otherEndpointId(), space)
        && executions
            .find(scope.executionId())
            .filter(
                active ->
                    active.actor().equals(actor)
                        && active.space().equals(space)
                        && active.turnId().equals(scope.turnId())
                        && copyRegistered(scope, active.environment(), target))
            .isPresent();
  }

  public void markRelocated(Grant grant) {
    tickets.markRelocated(grant);
  }

  public Issued relocate(UUID executionId, String reference, Operation operation) {
    var execution = executions.find(executionId).orElse(null);
    if (execution == null) {
      return null;
    }
    Daemon source = readyDaemon(execution.environment());
    if (source == null) {
      return null;
    }
    Grant previous =
        tickets.takeRelocated(reference, new DaemonSource(source, executionId), operation);
    if (previous == null
        || !execution.actor().equals(previous.userId())
        || !execution.space().equals(previous.spaceId())) {
      return null;
    }
    Daemon target = readyDaemon(previous.target().environmentId());
    if (target == null
        || !access.canUseEnv(execution.actor(), target.environmentId(), execution.space())) {
      return null;
    }
    ExecScope exec = previous.execScope();
    CopyScope copy = previous.copyScope();
    if (exec != null) {
      if (!exec.turnId().equals(execution.turnId())
          || exec.startBefore() <= clock.millis()
          || !execRegistered(exec, source.environmentId(), previous.target())
          || !operationLedger.relocate(exec.operationId(), previous.target(), target)) {
        return null;
      }
    } else if (copy == null
        || !copy.turnId().equals(execution.turnId())
        || readyDaemon(copy.otherEndpointId()) == null
        || !access.canUseEnv(execution.actor(), copy.otherEndpointId(), execution.space())
        || !copyRegistered(copy, source.environmentId(), previous.target())
        || (copy.mode().equals("upload")
            && !operationLedger.relocate(copy.operationId(), previous.target(), target))) {
      return null;
    }
    return tickets.replace(previous, target);
  }

  public Grant reserve(String reference, UUID target, Source source) {
    return tickets.reserve(reference, target, source);
  }

  public boolean allowed(Grant grant) {
    if (!isCurrent(grant.target())
        || !access.canUseEnv(grant.userId(), grant.target().environmentId(), grant.spaceId())) {
      return false;
    }
    if (grant.source() instanceof DaemonSource daemon) {
      CopyScope copy = grant.copyScope();
      if (copy != null) {
        return allowCopy(copy, grant.userId(), grant.spaceId(), grant.target())
            && isCurrent(daemon.daemon())
            && executions
                .find(daemon.executionId())
                .filter(active -> active.environment().equals(daemon.daemon().environmentId()))
                .isPresent();
      }
      ExecScope scope = grant.execScope();
      return scope != null
          && executions
              .find(daemon.executionId())
              .filter(
                  active ->
                      active.actor().equals(grant.userId())
                          && active.space().equals(grant.spaceId())
                          && active.turnId().equals(scope.turnId())
                          && active.environment().equals(daemon.daemon().environmentId()))
              .isPresent()
          && isCurrent(daemon.daemon())
          && execRegistered(scope, daemon.daemon().environmentId(), grant.target());
    }
    try {
      FileIntent file = grant.file();
      if (file == null) {
        return false;
      }
      if (file.receiptId() != null) {
        // Target owner rechecks the receipt on OPEN. An active host read lease is
        // not revoked merely by expiry while its carrier remains authorized.
        return true;
      }
      temp.authorizeUpload(
          grant.userId(),
          grant.spaceId(),
          grant.target(),
          file.cwd(),
          file.sessionId(),
          file.createRequestHash(),
          file.operationId());
      return true;
    } catch (DomainException denied) {
      return false;
    }
  }

  /** Only a routing lookup; callers must authorize the requested operation first. */
  public Daemon requireReadyDaemon(UUID environmentId) {
    Daemon peer = readyDaemon(environmentId);
    if (peer == null) {
      throw DomainException.unavailable("ENVIRONMENT_OFFLINE", "Target Environment is offline");
    }
    return peer;
  }

  public boolean isCurrent(Daemon daemon) {
    return daemon.equals(readyDaemon(daemon.environmentId()));
  }

  /** An offline target is not evidence of relocation. */
  public boolean hasReplacement(Daemon daemon) {
    Daemon current = readyDaemon(daemon.environmentId());
    return current != null && !daemon.equals(current);
  }

  private boolean execRegistered(ExecScope scope, UUID source, Daemon target) {
    return operationLedger
        .authorized(scope.operationId())
        .filter(
            op ->
                op.matches(Kind.EXEC, scope.executionId(), source, scope.turnId())
                    && op.host().equals(target.environmentId())
                    && op.instance().equals(target.instanceId()))
        .isPresent();
  }

  private boolean copyRegistered(CopyScope scope, UUID source, Daemon target) {
    return operationLedger
        .authorized(scope.operationId())
        .filter(op -> op.matches(Kind.COPY, scope.executionId(), source, scope.turnId()))
        .filter(
            op ->
                switch (scope.mode()) {
                  case "read" -> op.copyFrom().equals(target.environmentId())
                      && op.host().equals(scope.otherEndpointId());
                  case "upload" -> op.host().equals(target.environmentId())
                      && op.instance().equals(target.instanceId())
                      && op.copyFrom().equals(scope.otherEndpointId());
                  default -> false;
                })
        .isPresent();
  }

  public Daemon readyDaemon(UUID environment) {
    return jdbc.sql(
            """
        select daemon_instance_id, route_generation, daemon_public_key
          from environment_connection where environment_id=:id and status='READY'
           and lease_until > statement_timestamp()
        """)
        .param("id", environment)
        .query(
            (rs, row) ->
                new Daemon(
                    environment,
                    rs.getObject("daemon_instance_id", UUID.class),
                    rs.getObject("route_generation", UUID.class),
                    RelayTickets.encode(rs.getBytes("daemon_public_key"))))
        .optional()
        .orElse(null);
  }
}
