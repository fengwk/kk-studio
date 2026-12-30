package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Current four-state and head projection for a visible public Thread. */
@Component
public class ExecutionThreadStatusOperation implements ExecutionOperations.Operation {
  private final ExecutionSessionHistory histories;
  private final ObjectProvider<HarnessRuntime> runtimes;
  private final ObjectMapper json;
  private final JdbcClient jdbc;

  public ExecutionThreadStatusOperation(
      ExecutionSessionHistory histories,
      ObjectProvider<HarnessRuntime> runtimes,
      ObjectMapper json,
      JdbcClient jdbc) {
    this.histories = histories;
    this.runtimes = runtimes;
    this.json = json;
    this.jdbc = jdbc;
  }

  private record Response(
      UUID threadId,
      UUID sessionId,
      String name,
      ThreadRuntimeStatus status,
      UUID headEntryId,
      long version,
      Instant updatedAt,
      @Nullable UUID activeControlId,
      @Nullable Agent agent,
      @Nullable Waiting waiting) {}

  private record Agent(UUID id, @Nullable String name) {}

  private record Waiting(long subagents, long backgroundShells) {}

  @Override
  public String name() {
    return "thread.status";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public ExecutionResult execute(Execution execution, List<String> args) {
    UUID target;
    if (args.isEmpty()) {
      target = execution.rootThread();
    } else if (args.size() == 1) {
      UUID parsed = Uuids.parseCanonicalOrNull(args.getFirst());
      if (parsed == null) {
        return invalid();
      }
      target = parsed;
    } else {
      return invalid();
    }

    if (!histories.canQueryThread(execution, target)) {
      return forbidden();
    }
    var status =
        runtimes.getObject().getThreadStatuses(List.of(target)).stream().findFirst().orElse(null);
    if (status == null || !status.thread().id().equals(target)) {
      return forbidden();
    }
    var active = status.activeTurn();
    if (status.runtimeStatus() == ThreadRuntimeStatus.IDLE
        || active == null
        || !execution.actor().equals(active.actorId())
        || !execution.space().equals(active.spaceId())) {
      active = null;
    }
    Agent agent = null;
    Waiting waiting = null;
    if (active != null) {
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
    return ExecutionOperations.success(
        json,
        new Response(
            status.thread().id(),
            status.thread().sessionId(),
            status.thread().name(),
            status.runtimeStatus(),
            status.thread().headEntryId(),
            status.thread().version(),
            status.thread().updatedAt(),
            active == null ? null : active.controlId(),
            agent,
            waiting));
  }

  private Waiting waiting(UUID thread) {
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

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static ExecutionResult forbidden() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }
}
