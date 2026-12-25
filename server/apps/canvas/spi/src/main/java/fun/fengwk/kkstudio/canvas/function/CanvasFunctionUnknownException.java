package fun.fengwk.kkstudio.canvas.function;

/**
 * 外部任务可能存在，但无法确认它的结果：Runtime 将 Run 置为 {@code UNKNOWN}，保留本次 pin 并退出自动调度。
 *
 * <p>之后不会自动重新提交，由人工选择继续查询原任务或结束 Run。消息作为公开原因展示，应说明下一步，不得包含凭据或内部地址。
 */
public class CanvasFunctionUnknownException extends RuntimeException {

  public CanvasFunctionUnknownException(String message) {
    super(requireText(message));
  }

  private static String requireText(String message) {
    if (message == null || message.isBlank()) {
      throw new IllegalArgumentException("unknown reason must not be blank");
    }
    return message;
  }
}
