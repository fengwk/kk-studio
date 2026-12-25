package fun.fengwk.kkstudio.plugin.comfyui;

/**
 * ComfyUI HTTP 响应状态码非 2xx 的固定分类错误。
 *
 * <p>消息只保留状态码事实，绝不回显远端正文；状态码供提交边界区分 4xx（未受理）与 5xx（结果不确定）。
 */
final class ComfyuiHttpStatusException extends IllegalStateException {

  private final int statusCode;

  ComfyuiHttpStatusException(int statusCode) {
    super("ComfyUI request failed with HTTP " + statusCode);
    this.statusCode = statusCode;
  }

  int statusCode() {
    return statusCode;
  }
}
