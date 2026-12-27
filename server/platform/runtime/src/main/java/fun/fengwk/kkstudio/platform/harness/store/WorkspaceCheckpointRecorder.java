package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;
import fun.fengwk.kkstudio.work.DurableWorkStore;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Registers public root turn-end workspace checkpoints in the turn-closing transaction. Multiple
 * closures without a controllable boundary between them supersede earlier pending rows so a later
 * filesystem snapshot is never attributed to an older turn end.
 */
@Component
public class WorkspaceCheckpointRecorder implements WorkspaceCheckpointHook {

  private static final String LOCAL_DRIVER_ID = "local";
  private static final String PENDING_QUERY =
      "select exists (select 1 from workspace_checkpoint "
          + "where thread_id = ? and commit_id is null and unavailable_reason is null)";

  private final EnvironmentHostRoutes hostRoutes;
  private final ObjectProvider<ThreadWorkspaces> threadWorkspaces;

  public WorkspaceCheckpointRecorder(
      EnvironmentHostRoutes hostRoutes, ObjectProvider<ThreadWorkspaces> threadWorkspaces) {
    this.hostRoutes = Objects.requireNonNull(hostRoutes, "hostRoutes");
    this.threadWorkspaces = Objects.requireNonNull(threadWorkspaces, "threadWorkspaces");
  }

  @Override
  public void afterEntryInserted(PostgresqlHarnessTransaction tx, Entry entry) {
    if (entry.payload() instanceof TurnStartPayload start) {
      fenceTurnStart(tx, start);
      return;
    }
    if (entry.payload() instanceof TurnEndPayload end) {
      registerTurnEnd(tx, entry, end);
    }
  }

  private void fenceTurnStart(PostgresqlHarnessTransaction tx, TurnStartPayload start) {
    if (start.reason() != TurnStartReason.INPUT && start.reason() != TurnStartReason.CONTINUATION) {
      return;
    }
    ThreadState thread = tx.threads().find(start.ownerThreadId()).orElse(null);
    if (thread != null && isPending(tx, thread.rootThreadId())) {
      throw new WorkspaceCheckpointPendingException(thread.id(), thread.rootThreadId());
    }
  }

  private void registerTurnEnd(PostgresqlHarnessTransaction tx, Entry entry, TurnEndPayload end) {
    Optional<TurnStartPayload> startPayload =
        tx.entries()
            .find(end.turnStartEntryId())
            .map(Entry::payload)
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast);
    if (startPayload.isEmpty()) {
      return;
    }
    TurnStartPayload start = startPayload.get();
    ThreadState thread = tx.threads().find(start.ownerThreadId()).orElse(null);
    if (!isOwnPublicRootTurn(tx, thread)) {
      return;
    }

    UUID fallbackEnvironment = null;
    if (start.identity() != null && start.identity().placement() != null) {
      fallbackEnvironment = start.identity().placement().environmentId();
    }
    ThreadWorkspaces workspaces = threadWorkspaces.getIfAvailable();
    if (workspaces == null) {
      insertUnavailable(
          tx,
          entry.sessionId(),
          entry.id(),
          thread.id(),
          fallbackEnvironment,
          WorkspaceVersions.REASON_PLACEMENT_UNAVAILABLE);
      return;
    }
    Optional<Directory> placement = workspaces.find(thread.rootThreadId());
    if (placement.isEmpty()) {
      return;
    }
    Directory directory = placement.get();
    UUID environmentId = directory.environmentId();

    tx.updateJdbc(
        """
        update workspace_checkpoint
        set unavailable_reason = ?, updated_at = ?
        where thread_id = ? and commit_id is null and unavailable_reason is null
        """,
        WorkspaceVersions.REASON_BOUNDARY_SUPERSEDED,
        PostgresqlHarnessRows.timestamp(tx.now()),
        thread.id());

    if (directory.mode() != WorkspaceMode.MANAGED) {
      insertUnavailable(
          tx,
          entry.sessionId(),
          entry.id(),
          thread.id(),
          environmentId,
          WorkspaceVersions.REASON_EXISTING_WORKSPACE);
      return;
    }

    String immediateReason = immediateUnavailableReason(tx, thread, start, end);
    if (immediateReason != null) {
      insertUnavailable(
          tx, entry.sessionId(), entry.id(), thread.id(), environmentId, immediateReason);
      return;
    }

    Optional<HostStamp> ready = hostRoutes.ready(EnvironmentId.of(environmentId));
    if (ready.isEmpty()) {
      insertUnavailable(
          tx,
          entry.sessionId(),
          entry.id(),
          thread.id(),
          environmentId,
          WorkspaceVersions.REASON_HOST_DISCONNECTED);
      return;
    }

    tx.updateJdbc(
        """
        insert into workspace_checkpoint (
            session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id,
            commit_id, unavailable_reason, created_at, updated_at
        ) values (?, ?, ?, ?, ?, null, null, ?, ?)
        """,
        entry.sessionId(),
        entry.id(),
        thread.id(),
        environmentId,
        ready.get().daemonInstanceId(),
        PostgresqlHarnessRows.timestamp(tx.now()),
        PostgresqlHarnessRows.timestamp(tx.now()));
    DurableWorkStore work =
        WorkspaceCheckpoints.workStore(tx, WorkspaceCheckpoints.WORK_TYPE.value());
    work.request(entry.id(), environmentId);
  }

  private String immediateUnavailableReason(
      PostgresqlHarnessTransaction tx,
      ThreadState thread,
      TurnStartPayload start,
      TurnEndPayload end) {
    if (end.reason() == TurnEndReason.HISTORY_CUT) {
      return WorkspaceVersions.REASON_NORMALIZATION_CUT;
    }
    TurnIdentity identity = start.identity();
    if (identity != null
        && identity.agent() != null
        && LOCAL_DRIVER_ID.equals(identity.agent().driverId())) {
      return WorkspaceVersions.REASON_LOCAL_BOUNDARY;
    }
    if (start.reason() != TurnStartReason.INPUT && start.reason() != TurnStartReason.CONTINUATION) {
      return WorkspaceVersions.REASON_NON_MODEL_CONTROL;
    }
    boolean backgroundShellRunning =
        Boolean.TRUE.equals(
            tx.queryForObject(
                """
                select exists (
                    select 1 from harness_shell_job j
                    join harness_thread t on t.id = j.thread_id
                    where t.root_thread_id = ? and j.status in ('READY', 'RUNNING'))
                """,
                Boolean.class,
                thread.id()));
    return backgroundShellRunning ? WorkspaceVersions.REASON_CONCURRENT_WRITE : null;
  }

  private static boolean isOwnPublicRootTurn(PostgresqlHarnessTransaction tx, ThreadState thread) {
    return thread != null
        && thread.parentThreadId() == null
        && thread.rootThreadId().equals(thread.id())
        && thread.kind() == ThreadKind.USER
        && tx.isLocked(LockKey.thread(thread.id()));
  }

  private static boolean isPending(PostgresqlHarnessTransaction tx, UUID rootThreadId) {
    return Boolean.TRUE.equals(tx.queryForObject(PENDING_QUERY, Boolean.class, rootThreadId));
  }

  private static void insertUnavailable(
      PostgresqlHarnessTransaction tx,
      UUID sessionId,
      UUID turnEndEntryId,
      UUID threadId,
      UUID environmentId,
      String reason) {
    tx.updateJdbc(
        """
        insert into workspace_checkpoint (
            session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id,
            commit_id, unavailable_reason, created_at, updated_at
        ) values (?, ?, ?, ?, null, null, ?, ?, ?)
        """,
        sessionId,
        turnEndEntryId,
        threadId,
        environmentId,
        reason,
        PostgresqlHarnessRows.timestamp(tx.now()),
        PostgresqlHarnessRows.timestamp(tx.now()));
  }
}
