package fun.fengwk.kkstudio.plugin.opencli;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionFailedException;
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
      if (failure instanceof OpenCliHubException hubFailure && provesNotCreated(hubFailure)) {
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

  /** 只有请求没有发出，或远端以 4xx 明确未受理时，才能确认没有创建任务。 */
  private static boolean provesNotCreated(OpenCliHubException failure) {
    return switch (failure.kind()) {
      case CREDENTIAL_UNAVAILABLE,
          DISABLED,
          DESTINATION_REJECTED,
          UNREACHABLE,
          AUTH_REJECTED,
          HTTP_CLIENT_ERROR -> true;
      case HTTP_STATUS, PROTOCOL, INDETERMINATE -> false;
    };
  }

  static CanvasFunctionFailedException notCreated(String product, String reason) {
    return new CanvasFunctionFailedException(product + " generation was not created: " + reason);
  }

  static CanvasFunctionUnknownException outcomeUnknown(String product) {
    return new CanvasFunctionUnknownException(
        product + " submission outcome unknown; automatic resubmission is forbidden");
  }
}
