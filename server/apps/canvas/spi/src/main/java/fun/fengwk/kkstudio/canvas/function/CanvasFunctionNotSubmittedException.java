package fun.fengwk.kkstudio.canvas.function;

/**
 * Adapter 已明确确认本次外部任务未创建。在 {@link CanvasFunctionSubmission#submit()} 或恢复查询确认未创建时抛出；Runtime 将 Run 置为
 * {@code FAILED}，并把 {@link #getMessage()} 作为公开错误原因展示。
 *
 * <p>只有确认无法创建外部任务的失败才能抛出；普通异常、超时或无法确认的响应不能作为未提交的证据。原因会公开展示，不得包含凭据、远端正文或内部地址。
 */
public final class CanvasFunctionNotSubmittedException extends RuntimeException {

  public CanvasFunctionNotSubmittedException(String reason) {
    super(requireText(reason));
  }

  private static String requireText(String reason) {
    if (reason == null || reason.isBlank()) {
      throw new IllegalArgumentException("not-submitted reason must not be blank");
    }
    return reason;
  }
}
