package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;

import java.util.Map;

@Component
final class ExecutionThreadCancelJobOperation extends ExecutionThreadOperation {
  ExecutionThreadCancelJobOperation(
      ObjectProvider<HarnessThreadService> threads,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.cancel-job", threads, access, json, Option.CONTROL, Option.JOB);
  }

  @Override
  Object invoke(Target target, Arguments args) {
    String job = args.number(Option.JOB).toString();
    Long control = args.number(Option.CONTROL);
    threads().cancelJob(target, job, control);
    return Map.of(
        "status",
        "ACCEPTED",
        "threadId",
        target.threadId().toString(),
        "controlId",
        control.toString(),
        "jobId",
        job);
  }
}
