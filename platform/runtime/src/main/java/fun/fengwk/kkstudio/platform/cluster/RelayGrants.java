package fun.fengwk.kkstudio.platform.cluster;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.BrowserSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Daemon;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.DaemonSource;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Grant;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Issued;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Operation;
import fun.fengwk.kkstudio.platform.daemon.relay.RelayTickets.Source;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

/**
 * Node-local ticket authority. Route and access decisions are derived from current Studio facts.
 */
@Component
public final class RelayGrants {
  /** Implemented by the execution owner; returns empty for stopped or unrecognized executions. */
  @FunctionalInterface
  public interface ExecutionLookup {
    Optional<Execution> find(UUID originalExecutionId);
  }

  public record Execution(UUID actor, UUID space, Daemon daemon) {}

  private final JdbcClient jdbc;
  private final ChatSpaceAccess access;
  private final ObjectProvider<ExecutionLookup> executions;
  private final RelayTickets tickets;

  public RelayGrants(
      JdbcClient jdbc,
      ChatSpaceAccess access,
      ObjectProvider<ExecutionLookup> executions,
      Clock clock) {
    this.jdbc = jdbc;
    this.access = access;
    this.executions = executions;
    this.tickets = new RelayTickets(clock);
  }

  public Issued issueBrowser(BrowserSource source, UUID space, UUID target, String key) {
    if (!access.canUseEnv(source.userId(), target, space)) {
      return null;
    }
    Daemon peer = readyDaemon(target);
    return peer == null
        ? null
        : tickets.issue(source, source.userId(), space, key, peer, Operation.FILE);
  }

  /**
   * On the source owner, resolve a verified original execution (never accept Actor or space from
   * Go).
   */
  public Issued issueDaemon(UUID executionId, Daemon source, UUID targetId, Operation operation) {
    Execution execution = execution(executionId);
    if (execution == null
        || !source.equals(execution.daemon())
        || !source.equals(readyDaemon(source.environmentId()))
        || source.environmentId().equals(targetId)
        || !access.canUseEnv(execution.actor(), source.environmentId(), execution.space())
        || !access.canUseEnv(execution.actor(), targetId, execution.space())) {
      return null;
    }
    Daemon target = readyDaemon(targetId);
    return target == null
        ? null
        : tickets.issue(
            new DaemonSource(source, executionId),
            execution.actor(),
            execution.space(),
            source.publicKey(),
            target,
            operation);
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
      return new Execution(grant.userId(), grant.spaceId(), daemon.daemon())
              .equals(execution(daemon.executionId()))
          && isCurrent(daemon.daemon())
          && access.canUseEnv(grant.userId(), daemon.daemon().environmentId(), grant.spaceId());
    }
    return true;
  }

  private Execution execution(UUID id) {
    ExecutionLookup lookup = executions.getIfAvailable();
    return lookup == null ? null : lookup.find(id).orElse(null);
  }

  public boolean isCurrent(Daemon daemon) {
    return daemon.equals(readyDaemon(daemon.environmentId()));
  }

  private Daemon readyDaemon(UUID environment) {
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
