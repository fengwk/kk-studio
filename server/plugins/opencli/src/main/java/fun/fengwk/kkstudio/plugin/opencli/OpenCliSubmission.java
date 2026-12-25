package fun.fengwk.kkstudio.plugin.opencli;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionNotSubmittedException;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionSubmission;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionUnknownException;

import java.util.List;
import java.util.Map;

/** 一次 OpenCLI 提交：Hub 受理后立即返回执行 ID，不等待 CLI 进程结束。 */
@Slf4j
record OpenCliSubmission(
    OpenCliHubClient client,
    String product,
    List<String> argv,
    long timeoutMillis,
    Map<String, Object> state)
    implements CanvasFunctionSubmission {

  @Override
  public Map<String, Object> submit() {
    String executionId;
    try {
      executionId = client.execute(argv, timeoutMillis).id();
    } catch (RuntimeException failure) {
      if (failure instanceof OpenCliHubException hubFailure
          && OpenCliAdapterState.provesSubmitNotCreated(hubFailure)) {
        log.warn("{} submission rejected before creation kind={}", product, hubFailure.kind());
        throw notCreated(product, hubFailure.kind().name());
      }
      // 其余失败可能发生在 Hub 已受理后；只记录类型，不把远端内容交给用户。
      log.warn(
          "{} submission outcome unknown type={}", product, failure.getClass().getSimpleName());
      throw outcomeUnknown(product);
    }
    Map<String, Object> submitted = OpenCliAdapterState.copy(state);
    submitted.put(OpenCliAdapterState.EXECUTION_ID, executionId);
    return submitted;
  }

  static CanvasFunctionNotSubmittedException notCreated(String product, String reason) {
    return new CanvasFunctionNotSubmittedException(
        product + " generation was not created: " + reason);
  }

  static CanvasFunctionUnknownException outcomeUnknown(String product) {
    return new CanvasFunctionUnknownException(
        product + " submission outcome unknown; automatic resubmission is forbidden");
  }
}
