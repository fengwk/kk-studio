package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

import java.util.Set;

@Component
public class ExecutionThreadHistoryOperation implements ExecutionOperations.Operation {
  private final ExecutionSessionHistory histories;
  private final ObjectMapper json;

  public ExecutionThreadHistoryOperation(ExecutionSessionHistory histories, ObjectMapper json) {
    this.histories = histories;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.history";
  }

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    var execution = input.execution();
    var args = input.args();
    Long thread;
    Long anchor;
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
    int chars = ExecutionThreadPage.historyChars(detail, around, limit);
    var rows = histories.history(execution, thread, anchor, around, limit, chars);
    return rows == null
        ? ExecutionOperations.forbidden()
        : ExecutionThreadPage.render(json, rows, limit, true);
  }
}
