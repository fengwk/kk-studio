package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.spi.TurnResolveTransientException;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries.HostStamp;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostRoutes;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces.Directory;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceMode;
import fun.fengwk.kkstudio.platform.harness.access.WorkspaceVersions;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Registers public root turn-end workspace checkpoints in the turn-closing transaction. A prior
 * still-pending boundary is never overwritten: a colliding new capture boundary fails explicitly
 * via the processor's transient retry path after the earlier capture settles.
 */
@Component
public class WorkspaceCheckpointRecorder implements WorkspaceCheckpointHook {

  private static final String LOCAL_DRIVER_ID = "local";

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
      if (start.reason() == TurnStartReason.INPUT
          || start.reason() == TurnStartReason.CONTINUATION) {
        fenceExecutionStart(tx, start);
      }
      return;
    }
    if (entry.payload() instanceof NativeLaunchPayload launch) {
      // 原生进程启动后就可能改文件，不能等模型回合 Entry 到达才拦截上一回合尚未完成的采集。
      fenceExecutionStart(tx, launch);
      return;
    }
    if (entry.payload() instanceof TurnEndPayload end) {
      registerTurnEnd(tx, entry, end);
    }
  }

  @Override
  public void beforeCommit(PostgresqlHarnessTransaction tx) {
    // Deferring Work requests until callback completion lets business THREAD/TOOL work locks settle
    // first; WORK_TYPE rank 1000 then always acquires ascending Work locks without bypassing
    // WorkStore.
    for (UUID turnEndEntryId : tx.workspaceWorkRequests()) {
      if (WorkspaceCheckpoints.isPendingEntry(tx, turnEndEntryId)) {
        tx.work().request(new WorkTarget(WorkspaceCheckpoints.WORK_TYPE, turnEndEntryId));
      }
    }
  }

  private void fenceExecutionStart(PostgresqlHarnessTransaction tx, HistoryStartPayload start) {
    ThreadState thread = tx.threads().find(start.ownerThreadId()).orElse(null);
    if (thread != null && WorkspaceCheckpoints.isPendingThread(tx, thread.rootThreadId())) {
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

    if (WorkspaceCheckpoints.isPendingThread(tx, thread.id())) {
      // Never overwrite the older pending boundary or start a stale host snapshot for it. Throwing
      // TurnResolveTransientException rolls back this closure and triggers ThreadProcessor's
      // existing
      // ownership-fenced retry after the older capture settles.
      throw new TurnResolveTransientException(
          "previous workspace checkpoint capture is still pending for this Thread", null);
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
    tx.addWorkspaceWorkRequest(entry.id());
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
    return hasConcurrentWriters(tx, thread.id()) ? WorkspaceVersions.REASON_CONCURRENT_WRITE : null;
  }

  /**
   * Background shells, unfinished internal child tasks on the same execution tree, unconfirmed
   * tool/runtime exits and parallel non-terminal tools can all write after this logical TURN_END.
   */
  private static boolean hasConcurrentWriters(PostgresqlHarnessTransaction tx, UUID rootThreadId) {
    return Boolean.TRUE.equals(
        tx.queryForObject(
            """
            select (
                exists (
                    select 1 from harness_shell_job j
                    join harness_thread t on t.id = j.thread_id
                    where t.root_thread_id = ? and j.status in ('READY', 'RUNNING'))
                or exists (
                    select 1 from harness_thread_join j
                    where j.parent_thread_id in (
                        select id from harness_thread where root_thread_id = ?)
                      and j.terminal_entry_id is null)
                or exists (
                    select 1 from durable_work w
                    join harness_thread t on t.id = w.target_id
                    where t.root_thread_id = ? and t.id <> ? and w.target_kind = 'THREAD')
                or exists (
                    select 1 from harness_execution_exit x
                    join harness_thread t on t.id = x.thread_id
                    where t.root_thread_id = ? and x.status = 'UNCONFIRMED' and x.kind <> 'DRIVER')
                or exists (
                    select 1 from harness_tool_invocation i
                    join harness_thread t on t.id = i.thread_id
                    where t.root_thread_id = ? and i.status in ('READY', 'RUNNING'))
            )
            """,
            Boolean.class,
            rootThreadId,
            rootThreadId,
            rootThreadId,
            rootThreadId,
            rootThreadId,
            rootThreadId));
  }

  private static boolean isOwnPublicRootTurn(PostgresqlHarnessTransaction tx, ThreadState thread) {
    return thread != null
        && thread.parentThreadId() == null
        && thread.rootThreadId().equals(thread.id())
        && thread.kind() == ThreadKind.USER
        && tx.isLocked(LockKey.thread(thread.id()));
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
