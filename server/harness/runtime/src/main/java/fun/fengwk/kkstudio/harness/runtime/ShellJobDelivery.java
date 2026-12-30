package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.result.TextResultContent;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobReceipt;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;
import fun.fengwk.kkstudio.harness.api.job.ShellJob;
import fun.fengwk.kkstudio.harness.api.job.ShellJobStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadLifecycleCoordinator;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.harness.tool.codec.ToolResultJsonCodec;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 后台 shell 终态与回执在同一事务写入所属线程：恰好一条 {@code JOB_RESULT}。
 *
 * <p>回执已投递且远端退出已确认后任务行可以删除：交付时退出已确认则在此删除，否则由退出确认事务删除。
 */
final class ShellJobDelivery {

  private static final int MAX_TEXT_BYTES = 16 * 1024;
  private static final String TRUNCATED = "[truncated]\n";
  private static final String UNCONFIRMED_CANCEL_NOTE =
      "Cancellation was requested, but stop could not be confirmed (outcome remains UNKNOWN).";

  private ShellJobDelivery() {}

  static void deliver(HarnessStore.Transaction tx, ThreadState thread, ShellJob job) {
    var now = tx.now();
    JobReceipt receipt = receipt(job);
    var payload =
        new NotificationCommandPayload(
            new NotificationPayload(
                UUID.nameUUIDFromBytes(
                    ("shell-result:" + job.id()).getBytes(StandardCharsets.UTF_8)),
                NotificationKind.JOB_RESULT,
                thread.id(),
                receipt,
                null));
    var command =
        new ThreadCommand(
            thread.id(),
            thread.nextCommandSequence(),
            payload,
            CommandKeyKind.JOB_RESULT.forInvocation(job.id()),
            ThreadCommandPayloadJsonCodec.requestHash(payload),
            null,
            null,
            null,
            now,
            null,
            CommandKeyKind.JOB_RESULT);
    tx.commands().insert(List.of(command));
    tx.shellJobs().update(job.delivered(command.sequence(), now));
    ThreadLifecycleCoordinator.settleNotifications(tx, thread, List.of(command), now);
    if (tx.exits().find(job.id()).filter(fact -> !fact.state().confirmed()).isEmpty()) {
      tx.shellJobs().delete(job.id());
    }
  }

  private static JobReceipt receipt(ShellJob job) {
    String report = null;
    String error;
    if (job.result() == null) {
      error =
          job.status() == ShellJobStatus.UNKNOWN
              ? "The command started, but its outcome is unknown."
              : "The command did not start.";
    } else {
      ToolResult result = ToolResultJsonCodec.decode(job.result());
      String text =
          result.contents().stream()
              .filter(TextResultContent.class::isInstance)
              .map(content -> ((TextResultContent) content).text())
              .collect(Collectors.joining("\n"));
      var process = JsonValues.readTree(result.detailsJson()).path("process");
      if (process.isMissingNode()) {
        error = text;
      } else {
        report = text;
        error = reason(job.status(), process.path("exitCode").asInt(0));
      }
    }
    if (job.status() == ShellJobStatus.UNKNOWN && job.cancelReason() != null) {
      error =
          error == null || error.isBlank()
              ? UNCONFIRMED_CANCEL_NOTE
              : error + "\n" + UNCONFIRMED_CANCEL_NOTE;
    }
    return new JobReceipt(
        job.id().toString(),
        JobKind.SHELL,
        status(job.status()),
        job.title(),
        job.toolCallId(),
        null,
        tail(report),
        job.status() == ShellJobStatus.SUCCEEDED ? null : tail(error),
        job.cancelReason(),
        JobSource.KK);
  }

  /** 退出说明与完整输出位置都在末尾，因此超长时保留尾部。 */
  private static String tail(String text) {
    if (text == null) {
      return null;
    }
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    if (bytes.length <= MAX_TEXT_BYTES) {
      return text;
    }
    int start = bytes.length - (MAX_TEXT_BYTES - TRUNCATED.length());
    while ((bytes[start] & 0xc0) == 0x80) {
      start++;
    }
    return TRUNCATED + new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
  }

  private static String reason(ShellJobStatus status, int exitCode) {
    return switch (status) {
      case TIMED_OUT -> "The command timed out and was terminated.";
      case CANCELLED -> "The command was cancelled.";
      case UNKNOWN -> "The command outcome is unknown.";
      default -> exitCode == 0
          ? "The command did not complete normally."
          : "The command exited with code " + exitCode + ".";
    };
  }

  private static JobStatus status(ShellJobStatus status) {
    return switch (status) {
      case SUCCEEDED -> JobStatus.COMPLETED;
      case FAILED -> JobStatus.FAILED;
      case TIMED_OUT -> JobStatus.TIMED_OUT;
      case CANCELLED -> JobStatus.CANCELLED;
      case UNKNOWN -> JobStatus.UNKNOWN;
      case READY, RUNNING -> throw new IllegalStateException("shell job is not terminal");
    };
  }
}
