package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.util.Map;

@Component
final class ExecutionThreadYoloOperation extends ExecutionThreadOperation {
  ExecutionThreadYoloOperation(
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.yolo", threads, access, json, Option.ENABLED, Option.EXPECT_VERSION);
  }

  @Override
  Object invoke(Target target, Arguments args) {
    var updated = threads().updateYolo(target, args.enabled(), args.number(Option.EXPECT_VERSION));
    return Map.of(
        "threadId",
        updated.id().toString(),
        "version",
        updated.version(),
        "yoloEnabled",
        updated.yoloEnabled());
  }
}
