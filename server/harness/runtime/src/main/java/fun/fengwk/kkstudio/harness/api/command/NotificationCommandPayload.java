package fun.fengwk.kkstudio.harness.api.command;

import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;

import java.util.Objects;

/** 内部通知命令；应用时直接将同一份结构化内容写入历史。 */
public record NotificationCommandPayload(NotificationPayload notification)
    implements ThreadCommandPayload {
  public NotificationCommandPayload {
    Objects.requireNonNull(notification, "notification");
  }

  @Override
  public ThreadCommandType type() {
    return ThreadCommandType.NOTIFICATION;
  }
}
