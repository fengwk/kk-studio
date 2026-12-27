package fun.fengwk.kkstudio.platform.orchestration;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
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

  public ExecutionThreadStatusOperation(
      ExecutionSessionHistory histories,
      ObjectProvider<HarnessRuntime> runtimes,
      ObjectMapper json) {
    this.histories = histories;
    this.runtimes = runtimes;
    this.json = json;
  }

  private record Response(
      UUID threadId,
      UUID sessionId,
      String name,
      ThreadRuntimeStatus status,
      UUID headEntryId,
      long version,
      Instant updatedAt,
      @Nullable UUID activeTurnId) {}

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
    } else if (args.size() == 2 && "--thread".equals(args.get(0))) {
      UUID parsed = Uuids.parseCanonicalOrNull(args.get(1));
      if (parsed == null) {
        return invalid();
      }
      target = parsed;
    } else {
      return invalid();
    }

    ThreadState thread = histories.requireVisibleThread(execution, target);
    if (thread == null) {
      return forbidden();
    }
    var status =
        runtimes.getObject().getThreadStatuses(List.of(target)).stream().findFirst().orElse(null);
    if (status == null
        || !status.thread().id().equals(target)
        || histories.requireVisibleThread(execution, target) == null) {
      return forbidden();
    }
    var active = status.activeTurn();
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
            active == null ? null : active.turnId()));
  }

  private static ExecutionResult invalid() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
  }

  private static ExecutionResult forbidden() {
    return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
  }
}
