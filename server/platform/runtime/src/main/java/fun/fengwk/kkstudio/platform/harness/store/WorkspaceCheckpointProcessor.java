package fun.fengwk.kkstudio.platform.harness.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.ClaimedWork;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.environment.preparation.HostWorkspace;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Executes claimed workspace snapshots outside database transactions and records fenced outcomes.
 */
@Component
public class WorkspaceCheckpointProcessor {
  private static final Logger log = LoggerFactory.getLogger(WorkspaceCheckpointProcessor.class);
  private static final Pattern COMMIT_PATTERN = Pattern.compile("^(?:[0-9a-f]{40}|[0-9a-f]{64})$");

  private record Row(
      Long sessionId,
      Long turnEndEntryId,
      Long threadId,
      Long environmentId,
      UUID daemonInstanceId,
      String commitId,
      String unavailableReason) {}

  private final ObjectProvider<HarnessStore> stores;
  private final JdbcClient jdbc;
  private final EnvironmentHostRoutes hostRoutes;
  private final ObjectProvider<HostWorkspace> hostWorkspaces;

  public WorkspaceCheckpointProcessor(
      ObjectProvider<HarnessStore> stores,
      JdbcClient jdbc,
      EnvironmentHostRoutes hostRoutes,
      ObjectProvider<HostWorkspace> hostWorkspaces) {
    this.stores = Objects.requireNonNull(stores, "stores");
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.hostRoutes = Objects.requireNonNull(hostRoutes, "hostRoutes");
    this.hostWorkspaces = Objects.requireNonNull(hostWorkspaces, "hostWorkspaces");
  }

  public void process(ClaimedWork claim) {
    Objects.requireNonNull(claim, "claim");
    if (!WorkspaceCheckpoints.WORK_TYPE.equals(claim.target().type())) {
      throw new IllegalArgumentException("Unexpected work target: " + claim.target());
    }
    Optional<Row> found = load(claim.target().id());
    if (found.isEmpty()) {
      // A cascading deletion can remove the checkpoint after the worker claimed it.
      completeOwned(claim);
      return;
    }
    Row row = found.get();
    if (row.commitId() != null || row.unavailableReason() != null) {
      completeOwned(claim);
      return;
    }
    if (row.daemonInstanceId() == null || row.environmentId() == null) {
      settle(claim, row.threadId(), null, WorkspaceVersions.REASON_HOST_DISCONNECTED);
      return;
    }

    HostStamp stamp = new HostStamp(EnvironmentId.of(row.environmentId()), row.daemonInstanceId());
    Optional<HostStamp> current = hostRoutes.ready(stamp.environmentId());
    if (current.isEmpty()) {
      settle(claim, row.threadId(), null, WorkspaceVersions.REASON_HOST_DISCONNECTED);
      return;
    }
    if (!current.get().daemonInstanceId().equals(stamp.daemonInstanceId())) {
      settle(claim, row.threadId(), null, WorkspaceVersions.REASON_HOST_ROUTE_STALE);
      return;
    }

    HostWorkspace host = hostWorkspaces.getIfAvailable();
    if (host == null) {
      settle(claim, row.threadId(), null, WorkspaceVersions.REASON_HOST_WORKSPACE_UNAVAILABLE);
      return;
    }

    String commit = null;
    String failureReason = null;
    try {
      if (!host.available(stamp)) {
        failureReason = WorkspaceVersions.REASON_HOST_WORKSPACE_UNAVAILABLE;
      } else {
        commit =
            host.snapshot(
                new HostWorkspace.Target(stamp, row.sessionId(), row.threadId()),
                snapshotRequestKey(row.turnEndEntryId()));
        if (commit == null || !COMMIT_PATTERN.matcher(commit).matches()) {
          commit = null;
          failureReason = WorkspaceVersions.REASON_SNAPSHOT_FAILED;
        }
      }
    } catch (RuntimeException failure) {
      commit = null;
      failureReason = failureReason(failure);
      log.warn(
          "Workspace snapshot failed for session={} turnEndEntryId={} reason={}",
          row.sessionId(),
          row.turnEndEntryId(),
          failureReason);
    }
    settle(claim, row.threadId(), commit, failureReason);
  }

  // A recovered claim must replay the same host request, not allocate a second snapshot.
  static UUID snapshotRequestKey(Long turnEndEntryId) {
    return UUID.nameUUIDFromBytes(
        ("workspace-checkpoint:" + turnEndEntryId).getBytes(StandardCharsets.UTF_8));
  }

  private Optional<Row> load(Long turnEndEntryId) {
    return jdbc.sql(
            """
            select session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id,
                   commit_id, unavailable_reason
            from workspace_checkpoint where turn_end_entry_id = :id
            """)
        .param("id", turnEndEntryId)
        .query(
            (rs, rowNum) ->
                new Row(
                    rs.getObject("session_id", Long.class),
                    rs.getObject("turn_end_entry_id", Long.class),
                    rs.getObject("thread_id", Long.class),
                    rs.getObject("environment_id", Long.class),
                    rs.getObject("daemon_instance_id", UUID.class),
                    rs.getString("commit_id"),
                    rs.getString("unavailable_reason")))
        .optional();
  }

  private void completeOwned(ClaimedWork claim) {
    store()
        .transaction(
            tx -> {
              if (tx.work().lockClaimed(claim).isPresent()) {
                tx.work().complete(claim);
              }
              return null;
            });
  }

  private void settle(ClaimedWork claim, Long threadId, String commit, String failureReason) {
    // Strict lock order: owning Thread -> THREAD Work (rank 0) -> WS Work (rank 1000). THREAD wake
    // uses the already-locked WorkStore row; no DurableWorkStore bypass is involved.
    store()
        .transaction(
            tx -> {
              PostgresqlHarnessTransaction pgTx = (PostgresqlHarnessTransaction) tx;
              if (tx.threads().lock(threadId).isEmpty()) {
                if (tx.work().lockClaimed(claim).isPresent()) {
                  tx.work().complete(claim);
                }
                return null;
              }
              boolean hasThreadWork =
                  tx.work().lock(new WorkTarget(WorkTargetType.THREAD, threadId)).isPresent();
              if (tx.work().lockClaimed(claim).isEmpty()) {
                return null;
              }
              int updated =
                  pgTx.updateJdbc(
                      """
                  update workspace_checkpoint
                  set commit_id = ?, unavailable_reason = ?, updated_at = ?
                  where turn_end_entry_id = ? and commit_id is null and unavailable_reason is null
                  """,
                      commit,
                      failureReason,
                      PostgresqlHarnessRows.timestamp(tx.now()),
                      claim.target().id());
              tx.work().complete(claim);
              if (updated == 1 && hasThreadWork) {
                tx.work().request(new WorkTarget(WorkTargetType.THREAD, threadId));
              }
              return null;
            });
  }

  private HarnessStore store() {
    return stores.getObject();
  }

  private static String failureReason(RuntimeException failure) {
    if (failure instanceof DomainException domain) {
      if (EnvironmentHostQueries.HOST_PREPARATION_STALE.equals(domain.reason())) {
        return WorkspaceVersions.REASON_HOST_ROUTE_STALE;
      }
      if (EnvironmentHostQueries.HOST_PREPARATION_UNAVAILABLE.equals(domain.reason())) {
        return WorkspaceVersions.REASON_HOST_DISCONNECTED;
      }
    }
    return WorkspaceVersions.REASON_SNAPSHOT_FAILED;
  }
}
