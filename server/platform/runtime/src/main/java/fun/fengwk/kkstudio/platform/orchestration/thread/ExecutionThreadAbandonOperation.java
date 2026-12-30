package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.util.Map;

@Component
final class ExecutionThreadAbandonOperation extends ExecutionThreadOperation {
  ExecutionThreadAbandonOperation(
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.abandon", threads, access, json, Option.EXECUTION, Option.EXPECT_VERSION);
  }

  @Override
  Object invoke(Target target, Arguments args) {
    Long executionId = args.number(Option.EXECUTION);
    threads().abandonExecution(target, executionId, args.number(Option.EXPECT_VERSION));
    return Map.of(
        "status",
        "ACCEPTED",
        "threadId",
        target.threadId().toString(),
        "executionId",
        executionId.toString());
  }
}
