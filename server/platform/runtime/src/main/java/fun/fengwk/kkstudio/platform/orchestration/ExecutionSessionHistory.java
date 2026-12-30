package fun.fengwk.kkstudio.platform.orchestration;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery.Rows;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Reads public Thread status and history within the execution's visible Chat Space. */
@Component
public class ExecutionSessionHistory {
  // HarnessRuntime 通过 Shell 作业处理器、Daemon 与历史导出依赖会话历史。
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final SpaceAccess access;
  private final PublicThreadHistoryQuery query;
  private final JdbcClient jdbc;

  public ExecutionSessionHistory(
      ObjectProvider<HarnessRuntime> runtimes,
      SpaceAccess access,
      PublicThreadHistoryQuery query,
      JdbcClient jdbc) {
    this.runtimes = runtimes;
    this.access = access;
    this.query = query;
    this.jdbc = jdbc;
  }

  /** Returns a USER Thread whose Session is currently placed in the execution's space. */
  private @Nullable ThreadState requireVisibleThread(Execution execution, Long threadId) {
    ThreadState thread = runtimes.getObject().findThreadState(threadId).orElse(null);
    if (thread == null
        || thread.kind() != ThreadKind.USER
        || thread.parentThreadId() != null
        || !threadId.equals(thread.rootThreadId())) {
      return null;
    }
    var placement = access.visiblePlacement(execution.actor(), thread.sessionId());
    if (placement.isEmpty() || !placement.get().spaceId().equals(execution.space())) {
      return null;
    }
    return thread;
  }

  /** Rechecks the caller's current scope as well as an explicit target. */
  private boolean canQueryThread(Execution execution, Long target) {
    return (target.equals(execution.rootThread())
            || requireVisibleThread(execution, execution.rootThread()) != null)
        && requireVisibleThread(execution, target) != null;
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
  @Nullable Rows history(
      Execution execution,
      Long target,
      @Nullable Long anchor,
      boolean around,
      int limit,
      int chars) {
    return canQueryThread(execution, target)
        ? query.history(target, anchor, around, limit, chars)
        : null;
  }

  record Status(
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long threadId,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long sessionId,
      String name,
      ThreadRuntimeStatus status,
      @JsonFormat(shape = JsonFormat.Shape.STRING) Long headEntryId,
      long version,
      Instant updatedAt,
      @JsonFormat(shape = JsonFormat.Shape.STRING) @Nullable Long activeControlId,
      @Nullable Agent agent,
      @Nullable Waiting waiting) {}

  record Agent(@JsonFormat(shape = JsonFormat.Shape.STRING) Long id, @Nullable String name) {}

  record Waiting(long subagents, long backgroundShells) {}

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  @Nullable Status status(Execution execution, Long target) {
    if (!canQueryThread(execution, target)) {
      return null;
    }
    var status =
        runtimes.getObject().getThreadStatuses(List.of(target)).stream().findFirst().orElse(null);
    if (status == null || !status.thread().id().equals(target)) {
      return null;
    }
    var active = status.activeTurn();
    Long controlId = null;
    Agent agent = null;
    Waiting waiting = null;
    if (status.runtimeStatus() != ThreadRuntimeStatus.IDLE
        && active != null
        && execution.actor().equals(active.actorId())
        && execution.space().equals(active.spaceId())) {
      controlId = active.controlId();
      var ref = active.agent();
      agent =
          new Agent(
              ref.agentId(),
              jdbc.sql("select name from agent where id = :id and owner_user_id = :owner")
                  .param("id", ref.agentId())
                  .param("owner", ref.ownerId())
                  .query(String.class)
                  .optional()
                  .orElse(null));
      if (status.runtimeStatus() == ThreadRuntimeStatus.WAITING) {
        var counts = waiting(target);
        if (counts.subagents() > 0 || counts.backgroundShells() > 0) {
          waiting = counts;
        }
      }
    }
    var thread = status.thread();
    return new Status(
        thread.id(),
        thread.sessionId(),
        thread.name(),
        status.runtimeStatus(),
        thread.headEntryId(),
        thread.version(),
        thread.updatedAt(),
        controlId,
        agent,
        waiting);
  }

  private Waiting waiting(Long thread) {
    // Same direct unfinished facts as ExecutionActivity, without loading child or job details.
    return jdbc.sql(
            """
        select (select count(*) from harness_thread_join
                where parent_thread_id = :id and terminal_entry_id is null
                  and delivery = 'NOTIFY_PARENT') as subagents,
               (select count(*) from harness_shell_job
                where thread_id = :id and status in ('READY','RUNNING')) as background_shells
        """)
        .param("id", thread)
        .query(Waiting.class)
        .single();
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  EntryPath currentPath(Execution execution, Long threadId) {
    ThreadState thread = requireVisibleThread(execution, threadId);
    if (thread == null) {
      return null;
    }
    return runtimes.getObject().getThreadHistory(threadId).path();
  }

  /**
   * Captures user Thread heads first, then resolves each immutable prefix through that head. Later
   * appends cannot enter the export, even if the Thread advances while the other paths are read.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  List<FixedThreadHistory> fixedSessionHistories(Execution execution, Long sessionId) {
    var placement = access.visiblePlacement(execution.actor(), sessionId);
    if (placement.isEmpty() || !placement.get().spaceId().equals(execution.space())) {
      return null;
    }
    var runtime = runtimes.getObject();
    List<ThreadState> heads =
        runtime.listThreadsBySession(sessionId).stream()
            .filter(thread -> thread.kind() == ThreadKind.USER)
            .toList();
    List<FixedThreadHistory> result = new ArrayList<>(heads.size());
    for (ThreadState head : heads) {
      EntryPath current = runtime.getThreadHistory(head.id()).path();
      result.add(new FixedThreadHistory(head, prefixAtHead(current.entries(), head.headEntryId())));
    }
    return List.copyOf(result);
  }

  static List<Entry> prefixAtHead(List<Entry> currentPath, Long fixedHeadId) {
    int headIndex = -1;
    for (int i = 0; i < currentPath.size(); i++) {
      if (currentPath.get(i).id().equals(fixedHeadId)) {
        headIndex = i;
        break;
      }
    }
    if (headIndex < 0) {
      throw new IllegalStateException("Captured Thread head is not on its current history path");
    }
    return List.copyOf(currentPath.subList(0, headIndex + 1));
  }

  record FixedThreadHistory(ThreadState thread, List<Entry> entries) {
    FixedThreadHistory {
      entries = List.copyOf(entries);
    }
  }
}
