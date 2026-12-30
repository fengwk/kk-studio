package fun.fengwk.kkstudio.platform.orchestration.thread;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadService;
import fun.fengwk.kkstudio.platform.harness.http.HarnessThreadSettingsQuery;

@Component
final class ExecutionThreadSettingsOperation extends ExecutionThreadOperation {
  private final ObjectProvider<HarnessThreadSettingsQuery> settings;

  ExecutionThreadSettingsOperation(
      ObjectProvider<HarnessThreadService> threads,
      ObjectProvider<HarnessThreadSettingsQuery> settings,
      HarnessThreadExecutionAccess access,
      ObjectMapper json) {
    super("thread.settings", threads, access, json);
    this.settings = settings;
  }

  @Override
  Object invoke(Target target, Arguments args) {
    return settings.getObject().get(target);
  }
}
