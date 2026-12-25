package fun.fengwk.kkstudio.harness.api.command;

/** Thread mailbox 接受的 typed command 的最终集合（YOLO 走直接控制 API，不经过 mailbox）。 */
public enum ThreadCommandType {
  USER_MESSAGE,
  CUSTOM_MESSAGE,
  /** 系统通知：只由 Runtime 内部接受，普通 HTTP 客户端不允许提交。 */
  NOTIFICATION;

  /** 该 command 是否贡献一条会话消息。 */
  public boolean isMessage() {
    return this == USER_MESSAGE || this == CUSTOM_MESSAGE;
  }

  /** 该 command 是否为系统通知。 */
  public boolean isNotification() {
    return this == NOTIFICATION;
  }
}
