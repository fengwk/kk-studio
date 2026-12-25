package fun.fengwk.kkstudio.canvas.function;

/**
 * 已确认本次运行不会有结果：外部任务没有创建，或外部服务报告任务失败。Runtime 将 Run 置为 {@code FAILED} 并释放资源，把 {@link #getMessage()}
 * 作为公开原因展示。
 *
 * <p>连接失败、超时或看不懂的响应都不是证据。原因会公开展示，不得包含凭据、远端正文或内部地址。
 */
public final class CanvasFunctionFailedException extends RuntimeException {

  public CanvasFunctionFailedException(String reason) {
    super(requireText(reason));
  }

  private static String requireText(String reason) {
    if (reason == null || reason.isBlank()) {
      throw new IllegalArgumentException("failure reason must not be blank");
    }
    return reason;
  }
}
