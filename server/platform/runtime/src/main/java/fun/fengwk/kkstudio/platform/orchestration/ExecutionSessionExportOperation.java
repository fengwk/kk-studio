package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.temp.HistoryTempMaterializer;
import fun.fengwk.kkstudio.platform.temp.HistoryTempMaterializer.Section;
import fun.fengwk.kkstudio.platform.temp.TempExecutionTarget;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Exports fixed-at-start visible user Thread heads as Markdown in the execution's managed Temp. */
@Component
class ExecutionSessionExportOperation implements ExecutionOperations.Operation {
  private final ExecutionSessionHistory histories;
  private final HistoryTempMaterializer materializer;
  private final ObjectMapper json;

  ExecutionSessionExportOperation(
      ExecutionSessionHistory histories, HistoryTempMaterializer materializer, ObjectMapper json) {
    this.histories = histories;
    this.materializer = materializer;
    this.json = json;
  }

  @Override
  public String name() {
    return "session.export";
  }

  @Override
  public ExecutionResult execute(Execution execution, List<String> args) {
    UUID sessionId;
    if (args.isEmpty()) {
      sessionId = execution.session();
    } else if (args.size() == 1) {
      sessionId = ExecutionSessionHistory.parseCanonicalUuid(args.getFirst());
      if (sessionId == null) {
        return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
      }
    } else {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS);
    }
    var threads = histories.fixedSessionHistories(execution, sessionId);
    if (threads == null) {
      return ExecutionOperations.failure(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
    var sections =
        threads.stream()
            .map(
                thread ->
                    new Section(
                        thread.thread().name() + " (`" + thread.thread().id() + "`)",
                        thread.entries()))
            .toList();
    var publication =
        materializer.publish(
            new TempExecutionTarget(
                execution.actor(),
                execution.space(),
                execution.session(),
                execution.environment(),
                execution.cwd()),
            "session-" + sessionId + "-history.md",
            sections);
    return ExecutionOperations.success(json, Map.of("path", publication.path()));
  }
}
