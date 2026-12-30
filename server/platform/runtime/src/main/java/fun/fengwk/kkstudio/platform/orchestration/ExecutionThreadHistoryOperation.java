package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Component
public class ExecutionThreadHistoryOperation implements ExecutionOperations.Operation {
  private final ExecutionSessionHistory histories;
  private final PublicThreadHistoryQuery query;
  private final ObjectMapper json;

  public ExecutionThreadHistoryOperation(
      ExecutionSessionHistory histories, PublicThreadHistoryQuery query, ObjectMapper json) {
    this.histories = histories;
    this.query = query;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.history";
  }

  @Override
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
  public ExecutionResult execute(Execution execution, List<String> args) {
    UUID thread;
    UUID anchor;
    boolean around;
    boolean detail;
    int limit;
    try {
      int offset = !args.isEmpty() && !args.getFirst().startsWith("--") ? 1 : 0;
      thread = offset == 0 ? execution.rootThread() : ExecutionThreadPage.id(args.getFirst());
      var options =
          ExecutionThreadPage.options(
              args, offset, Set.of("--limit", "--from", "--around", "--detail"));
      around = options.containsKey("--around");
      detail = options.containsKey("--detail");
      if ((around && options.containsKey("--from"))
          || (detail && !"true".equals(options.get("--detail")))) {
        return ExecutionOperations.invalid();
      }
      var rawAnchor = options.get(around ? "--around" : "--from");
      anchor = rawAnchor == null ? null : ExecutionThreadPage.id(rawAnchor);
      limit = ExecutionThreadPage.limit(options);
    } catch (IllegalArgumentException invalid) {
      return ExecutionOperations.invalid();
    }
    if (!histories.canQueryThread(execution, thread)) {
      return ExecutionOperations.forbidden();
    }
    return ExecutionThreadPage.render(
        json,
        query.history(
            thread, anchor, around, limit, ExecutionThreadPage.historyChars(detail, around, limit)),
        limit,
        true);
  }
}
