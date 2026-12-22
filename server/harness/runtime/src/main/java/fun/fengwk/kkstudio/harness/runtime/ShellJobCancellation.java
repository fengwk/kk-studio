package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.ShellJobCancelReason;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.UUID;

/** 单任务停止与已删除 shell 行的历史重放鉴权；调用方已取得树锁和线程锁。 */
final class ShellJobCancellation {
  private ShellJobCancellation() {}

  static boolean cancel(
      HarnessStore.Transaction tx,
      ThreadState thread,
      UUID jobId,
      UUID actorId,
      UUID turnId,
      DriverRegistry drivers,
      ShellJobs jobs) {
    var found = tx.shellJobs().find(jobId);
    if (found.isPresent()) {
      var job = found.orElseThrow();
      if (!thread.id().equals(job.threadId())) {
        throw notFound();
      }
      var start =
          (TurnStartPayload) tx.entries().find(job.turnStartEntryId()).orElseThrow().payload();
      requireActor(start.identity(), actorId);
      if (job.status().terminal() || job.cancelReason() != null) {
        return true;
      }
      TurnAdmission.requireActor(tx, thread, turnId, actorId, drivers);
      jobs.requestCancel(tx, jobId, ShellJobCancelReason.USER);
      return true;
    }
    var command = tx.commands().findByIdempotencyKey(thread.id(), jobId);
    if (command.isEmpty()
        || !(command.orElseThrow().payload() instanceof NotificationCommandPayload notification)
        || notification.kind() != NotificationKind.JOB_RESULT
        || notification.job().kind() != JobKind.SHELL
        || !jobId.toString().equals(notification.job().jobId())) {
      return false;
    }
    // job.started is the immutable result of the original shell invocation, not the possibly later
    // execution that received its asynchronous result. Match the UUID, never the reusable call ID.
    TurnIdentity identity = null;
    for (var entry : tx.entries().loadPath(thread.headEntryId()).entries()) {
      if (entry.payload() instanceof TurnStartPayload start) {
        identity = thread.id().equals(start.ownerThreadId()) ? start.identity() : null;
      } else if (entry.payload() instanceof MessagePayload message && identity != null) {
        for (var content : message.message().contents()) {
          if (content instanceof ToolResultMessageContent result && result.detailsJson() != null) {
            var details = HarnessJson.STRICT.readTree(result.detailsJson());
            if ("job.started".equals(details.path("kind").asString())
                && jobId.toString().equals(details.path("jobId").asString())) {
              requireActor(identity, actorId);
              return true;
            }
          }
        }
      }
    }
    throw notFound();
  }

  private static void requireActor(TurnIdentity identity, UUID actorId) {
    if (identity == null || !actorId.equals(identity.actorId())) {
      throw notFound();
    }
  }

  private static DomainException notFound() {
    return DomainException.notFound("job", "Job not found");
  }
}
