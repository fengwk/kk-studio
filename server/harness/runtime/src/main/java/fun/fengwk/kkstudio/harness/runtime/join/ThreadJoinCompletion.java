package fun.fengwk.kkstudio.harness.runtime.join;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoinReceipt;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Join 结果交付的共享实现：把已冻结的 Join 投影为固定回执，构造一条 {@link NotificationKind#JOB_RESULT} 系统通知命令交付给父
 * Thread，并给出待写入的 Join 交付事实。
 *
 * <p>执行终止边界、Join 结果冻结与父通知接受在同一事务提交；父为 STOPPED 时由调用方把通知直接固化到历史而不唤醒模型。通知内容与来源在冻结时 确定，重复交付不从子 Thread
 * 最新 head 重建旧结果。
 */
public final class ThreadJoinCompletion {

  /** 一次交付所需的父 Thread 命令与对应的 Join 交付事实；调用方负责写入命令、推进序列与更新 Join。 */
  public record Delivery(ThreadCommand command, ThreadJoin delivered) {}

  private ThreadJoinCompletion() {}

  /**
   * 投影 Join 结果并构造一条父 Thread 完成通知命令。
   *
   * <p>通知 identity 由 invocationId 确定派生，重复交付同一 Join 得到同一 notificationId（幂等）。
   */
  public static Delivery buildDelivery(
      HarnessStore.Transaction tx,
      ThreadJoin matched,
      ThreadState parent,
      long sequence,
      Instant now) {
    Objects.requireNonNull(tx, "tx");
    Objects.requireNonNull(matched, "matched");
    Objects.requireNonNull(parent, "parent");
    Objects.requireNonNull(now, "now");
    ThreadJoinReceipt receipt =
        ThreadJoinProjector.INSTANCE
            .project(tx, matched)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "cannot project receipt for matched join " + matched.invocationId()));
    NotificationCommandPayload payload =
        new NotificationCommandPayload(
            notificationId(matched.invocationId()),
            NotificationKind.JOB_RESULT,
            matched.childThreadId(),
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(new TextMessageContent(receipt.renderCompletionXml()))),
            new JobReceipt(
                matched.invocationId().toString(),
                JobKind.SUBAGENT,
                switch (receipt.outcome()) {
                  case COMPLETED -> JobStatus.COMPLETED;
                  case ERROR -> JobStatus.FAILED;
                  case CANCELLED -> JobStatus.CANCELLED;
                },
                matched.title(),
                matched.toolCallId(),
                receipt.agent(),
                receipt.childThreadId(),
                bounded(receipt.report() != null ? receipt.report() : receipt.partialResult()),
                bounded(receipt.error())),
            dispatchIdentity(tx, matched));
    ThreadCommand command =
        new ThreadCommand(
            parent.id(),
            sequence,
            payload,
            matched.invocationId(),
            ThreadCommandPayloadJsonCodec.requestHash(payload),
            null,
            null,
            null,
            now);
    return new Delivery(command, matched.delivered(sequence, now));
  }

  static String bounded(String text) {
    if (text == null || text.getBytes(StandardCharsets.UTF_8).length <= 16384) {
      return text;
    }
    String marker = "\n[truncated]";
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    int end = 16384 - marker.getBytes(StandardCharsets.UTF_8).length;
    while (end > 0 && (bytes[end] & 0xc0) == 0x80) {
      end--;
    }
    return new String(bytes, 0, end, StandardCharsets.UTF_8) + marker;
  }

  private static TurnIdentity dispatchIdentity(HarnessStore.Transaction tx, ThreadJoin matched) {
    var source =
        tx.commands().find(matched.childThreadId(), matched.sourceCommandSequence()).orElseThrow();
    return source.payload() instanceof UserMessageCommandPayload message
        ? message.dispatchIdentity()
        : null;
  }

  /** 由 Join invocationId 确定派生的通知 identity（同一 Join 重复交付幂等）。 */
  public static UUID notificationId(UUID invocationId) {
    Objects.requireNonNull(invocationId, "invocationId");
    return UUID.nameUUIDFromBytes(
        ("subagent-result:" + invocationId).getBytes(StandardCharsets.UTF_8));
  }
}
