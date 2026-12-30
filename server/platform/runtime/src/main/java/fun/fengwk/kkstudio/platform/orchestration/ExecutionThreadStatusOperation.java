package fun.fengwk.kkstudio.platform.orchestration;

import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.ExecutionRequest;

/** Current four-state and head projection for a visible public Thread. */
@Component
public class ExecutionThreadStatusOperation implements ExecutionOperations.Operation {
  private final ExecutionSessionHistory histories;
  private final ObjectMapper json;

  public ExecutionThreadStatusOperation(ExecutionSessionHistory histories, ObjectMapper json) {
    this.histories = histories;
    this.json = json;
  }

  @Override
  public String name() {
    return "thread.status";
  }

  @Bean
  ExecutionOperations.Operation executionThreadExecution() {
    return new ExecutionOperations.Operation() {
      public String name() {
        return "thread.execution";
      }

      public ExecutionResult execute(ExecutionRequest input) {
        return project(input, true);
      }
    };
  }

  private record Branch(
      String threadId, String sessionId, String name, String headEntryId, String version) {}

  @Override
  public ExecutionResult execute(ExecutionRequest input) {
    return project(input, false);
  }

  private ExecutionResult project(ExecutionRequest input, boolean executionView) {
    var execution = input.execution();
    var args = input.args();
    if (args.size() > 1) {
      return ExecutionOperations.invalid();
    }
    Long target =
        args.isEmpty() ? execution.rootThread() : ExecutionOperations.parseId(args.getFirst());
    if (target == null) {
      return ExecutionOperations.invalid();
    }
    var status = histories.status(execution, target);
    return status == null
        ? ExecutionOperations.forbidden()
        : ExecutionOperations.success(
            json,
            executionView
                ? status
                : new Branch(
                    status.threadId().toString(),
                    status.sessionId().toString(),
                    status.name(),
                    status.headEntryId().toString(),
                    Long.toString(status.version())));
  }
}
