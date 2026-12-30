package fun.fengwk.kkstudio.studio;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentWorkRoutes;
import fun.fengwk.kkstudio.work.DurableWorkStore;
import fun.fengwk.kkstudio.work.JdbcDurableWorkJdbc;
import fun.fengwk.kkstudio.work.ServiceableRoutes;
import fun.fengwk.kkstudio.work.WorkClaim;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/** Retains the original placement independently of the deleted session and its cascading rows. */
@Service
public final class ManagedWorkspaceCleanup {
  static final String WORK_TYPE = "WS_CLEANUP";
  private static final Logger LOGGER = System.getLogger(ManagedWorkspaceCleanup.class.getName());
  private static final Duration RETRY = Duration.ofMinutes(1);
  private final JdbcClient jdbc;
  private final TransactionTemplate transactions;
  private final DurableWorkStore work;
  private final EnvironmentHostQueries hosts;
  private final HostWorkspace host;
  private final ServiceableRoutes routes;

  @Autowired
  public ManagedWorkspaceCleanup(
      JdbcClient jdbc,
      PlatformTransactionManager tm,
      NotificationBus notifications,
      EnvironmentHostQueries hosts,
      HostWorkspace host,
      @Qualifier("nodeInstanceId") UUID nodeId) {
    this(
        jdbc,
        tm,
        notifications,
        hosts,
        host,
        new EnvironmentWorkRoutes(new JdbcDurableWorkJdbc(jdbc, tm), nodeId));
  }

  ManagedWorkspaceCleanup(
      JdbcClient jdbc,
      PlatformTransactionManager tm,
      NotificationBus notifications,
      EnvironmentHostQueries hosts,
      HostWorkspace host,
      ServiceableRoutes routes) {
    this.jdbc = jdbc;
    transactions = new TransactionTemplate(tm);
    work = new DurableWorkStore(WORK_TYPE, jdbc, tm, notifications);
    this.hosts = hosts;
    this.host = host;
    this.routes = routes;
  }

  /** Call under the deletion scope lock, before removing the managed placement. */
  public void enqueue(Long environmentId, Long sessionId, Long threadId, boolean lastSession) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Workspace cleanup must join the deletion transaction");
    }
    int inserted =
        jdbc.sql(
                """
                insert into space_workspace_cleanup (thread_id, session_id, environment_id, cwd, last_session)
                select w.thread_id, s.session_id, s.environment_id, w.cwd, :last
                from space_session s join space_thread_workspace w on w.session_id = s.session_id
                where s.session_id = :session and s.environment_id = :environment
                  and s.workspace_mode = 'MANAGED' and w.thread_id = :thread
                  and :last = (not exists (
                    select 1 from space_thread_workspace sibling
                    where sibling.session_id = s.session_id and sibling.thread_id <> w.thread_id))
                for update of s, w
                """)
            .param("thread", threadId)
            .param("session", sessionId)
            .param("environment", environmentId)
            .param("last", lastSession)
            .update();
    if (inserted != 1) {
      throw new IllegalStateException("Unconfirmed managed workspace deletion scope");
    }
    work.request(threadId, environmentId);
  }

  Optional<WorkClaim> claim() {
    return work.claimNext(UUID.randomUUID(), Duration.ofMinutes(2), routes);
  }

  void returnUnstarted(WorkClaim claim) {
    work.releasePreservingDue(claim);
  }

  void dispatch(WorkClaim claim) {
    var proof = transactions.execute(status -> prepare(claim));
    if (proof == null) {
      return;
    }
    try {
      var environment = EnvironmentId.of(claim.routeKey());
      var stamp =
          hosts
              .ready(environment)
              .filter(s -> s.environmentId().equals(environment))
              .orElseThrow(() -> EnvironmentHostQueries.unavailable("Cleanup host not ready"));
      host.deleteManaged(
          new HostWorkspace.Target(stamp, proof.sessionId(), claim.targetId()),
          proof.lastSession());
      hosts.requireCurrent(stamp);
    } catch (DomainException failure) {
      LOGGER.log(Level.WARNING, "Workspace cleanup retained: code=" + failure.reason());
      transactions.executeWithoutResult(
          status -> {
            if (current(claim)) {
              work.reschedule(claim, RETRY);
            }
          });
      return;
    }
    transactions.executeWithoutResult(
        status -> {
          if (!current(claim)) {
            return;
          }
          if (jdbc.sql(
                      """
                      delete from space_workspace_cleanup where thread_id = ? and session_id = ?
                        and environment_id = ? and cwd = ? and last_session = ?
                      """)
                  .params(
                      claim.targetId(),
                      proof.sessionId(),
                      claim.routeKey(),
                      proof.cwd(),
                      proof.lastSession())
                  .update()
              != 1) {
            throw new IllegalStateException("Workspace cleanup evidence changed");
          }
          work.finishUnchangedClaim(claim, null);
        });
  }

  private boolean current(WorkClaim claim) {
    var locked = work.lockClaimed(claim);
    if (locked.isEmpty()) {
      return false;
    }
    var row = locked.get();
    if (row.wakeVersion() != claim.claimedWakeVersion()) {
      work.release(claim);
      return false;
    }
    if (claim.routeKey() == null || !claim.routeKey().equals(row.state().routeKey())) {
      work.reschedule(claim, RETRY);
      return false;
    }
    return true;
  }

  private record Proof(Long sessionId, String cwd, boolean lastSession) {}

  private Proof prepare(WorkClaim claim) {
    if (!current(claim)) {
      return null;
    }
    // Every predecessor retains its proof until Work completion, even while offline or leased.
    var proof =
        jdbc.sql(
                """
                select c.session_id, c.cwd, c.last_session from space_workspace_cleanup c
                where c.thread_id = ? and c.environment_id = ?
                  and not exists (select 1 from space_thread_workspace w where w.thread_id = c.thread_id)
                  and (not c.last_session or (
                    not exists (select 1 from space_session s where s.session_id = c.session_id)
                    and not exists (select 1 from space_workspace_cleanup p
                                    where p.session_id = c.session_id and p.thread_id <> c.thread_id)))
                for update of c
                """)
            .params(claim.targetId(), claim.routeKey())
            .query((rs, n) -> new Proof(rs.getLong(1), rs.getString(2), rs.getBoolean(3)))
            .optional();
    if (proof.isEmpty() || shared(claim, proof.get())) {
      LOGGER.log(
          Level.WARNING, "Workspace cleanup retained: pending references or unconfirmed placement");
      work.reschedule(claim, RETRY);
      return null;
    }
    return proof.get();
  }

  // Paths are evidence for vetoing a delete only. The daemon receives IDs, never this path.
  private boolean shared(WorkClaim claim, Proof proof) {
    String cwd = proof.cwd().replace('\\', '/');
    String suffix = "/threads/" + claim.targetId();
    if (!cwd.endsWith("/" + proof.sessionId() + suffix)) {
      return true;
    }
    String scope = proof.lastSession() ? cwd.substring(0, cwd.length() - suffix.length()) : cwd;
    return jdbc.sql(
            """
            select exists (
              select 1 from (
                select lower(rtrim(replace(coalesce(w.cwd, s.cwd), chr(92), '/'), '/')) as path
                from space_session s left join space_thread_workspace w on w.session_id = s.session_id
                where s.environment_id = :environment
              ) live where starts_with(path || '/', lower(:scope) || '/')
                        or starts_with(lower(:scope) || '/', path || '/')
            )
            """)
        .param("environment", claim.routeKey())
        .param("scope", scope)
        .query(Boolean.class)
        .single();
  }
}
