package fun.fengwk.kkstudio.harness.runtime.thread;

import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 排队系统通知写入历史的唯一入口。 */
public final class NotificationHistory {

  private NotificationHistory() {}

  /**
   * 按给定顺序把通知命令追加为 NOTIFICATION Entry，并标记命令已应用到自身 Entry。
   *
   * @param commands 已按 sequence 升序的通知命令，不能为空
   * @return 追加后的 head；推进 Thread 由调用方负责
   */
  public static UUID append(
      HarnessStore.Transaction tx,
      UUID sessionId,
      UUID head,
      List<ThreadCommand> commands,
      Instant now) {
    List<ThreadCommand> applied = new ArrayList<>(commands.size());
    for (ThreadCommand command : commands) {
      NotificationCommandPayload payload = (NotificationCommandPayload) command.payload();
      UUID entryId = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  entryId,
                  sessionId,
                  head,
                  new NotificationPayload(
                      payload.notificationId(),
                      payload.kind(),
                      payload.sourceThreadId(),
                      payload.message(),
                      payload.job()),
                  now));
      applied.add(command.markApplied(entryId));
      head = entryId;
    }
    tx.commands().update(applied);
    return head;
  }
}
