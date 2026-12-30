package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.util.Map;

@Component
final class ExecutionThreadCompactOperation extends ExecutionThreadOperation {
  ExecutionThreadCompactOperation(
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.compact", threads, access, json, Option.HEAD);
  }

  @Override
  Object invoke(Target target, Arguments args) {
    var acceptance = threads().compact(target, args.number(Option.HEAD));
    return Map.of(
        "status",
        "ACCEPTED",
        "threadId",
        acceptance.thread().id().toString(),
        "controlId",
        acceptance.controlId().toString(),
        "compactionStartEntryId",
        acceptance.compactionStartEntryId().toString());
  }
}
