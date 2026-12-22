package fun.fengwk.kkstudio.harness.api.job;

import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** 后台 shell 权威记录。身份与请求冻结；终态只允许首次写入。 */
public record ShellJob(
    UUID id,
    UUID threadId,
    UUID turnStartEntryId,
    EnvironmentId environmentId,
    String toolCallId,
    String title,
    String request,
    ShellJobStatus status,
    ShellJobCancelReason cancelReason,
    String result,
    Long deliveryCommandSequence,
    Instant createdAt,
    Instant updatedAt,
    Instant startedAt,
    Instant endedAt,
    Instant deadlineAt) {

  public ShellJob {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(turnStartEntryId, "turnStartEntryId");
    Objects.requireNonNull(environmentId, "environmentId");
    Objects.requireNonNull(status, "status");
    if (title == null || title.isBlank() || title.length() > 200) {
      throw new IllegalArgumentException("title must be nonblank and at most 200 characters");
    }
    if (toolCallId != null && toolCallId.length() > 256) {
      throw new IllegalArgumentException("toolCallId must be at most 256 characters");
    }
    request = JsonValues.requireJsonObject(request, "request");
    if (result != null) {
      result = JsonValues.requireJsonObject(result, "result");
    }
    MillisecondTime.requireMillisecondPrecision(Objects.requireNonNull(createdAt, "createdAt"));
    MillisecondTime.requireMillisecondPrecision(Objects.requireNonNull(updatedAt, "updatedAt"));
    for (Instant instant : new Instant[] {startedAt, endedAt, deadlineAt}) {
      if (instant != null) {
        MillisecondTime.requireMillisecondPrecision(instant);
      }
    }
    if (status.terminal() != (endedAt != null)) {
      throw new IllegalArgumentException("endedAt is present iff terminal");
    }
    Objects.requireNonNull(deadlineAt, "deadlineAt");
    if (!deadlineAt.isAfter(createdAt)) {
      throw new IllegalArgumentException("deadline must follow registration");
    }
    if (status == ShellJobStatus.RUNNING && startedAt == null
        || status == ShellJobStatus.READY && startedAt != null
        || status.terminal()
            && status != ShellJobStatus.CANCELLED
            && status != ShellJobStatus.TIMED_OUT
            && startedAt == null) {
      throw new IllegalArgumentException("invalid shell job execution timestamps");
    }
    if (deliveryCommandSequence != null && (!status.terminal() || deliveryCommandSequence <= 0)) {
      throw new IllegalArgumentException(
          "delivery requires a terminal job and a positive sequence");
    }
    if (!status.terminal() && result != null) {
      throw new IllegalArgumentException("only a terminal job has a result");
    }
  }

  public ShellJob requestCancellation(ShellJobCancelReason reason, Instant now) {
    Objects.requireNonNull(reason, "reason");
    if (status.terminal() || cancelReason != null) {
      return this;
    }
    return copy(status, reason, result, startedAt, endedAt, deadlineAt, now);
  }

  /** 仅在 Transport 明确保证 INVOKE 未发送时调用；deadline 与取消意图保持不变。 */
  public ShellJob notSent(Instant now) {
    if (status != ShellJobStatus.RUNNING) {
      throw new IllegalStateException("only RUNNING can be reset after a definitely-unsent invoke");
    }
    return copy(ShellJobStatus.READY, cancelReason, null, null, null, deadlineAt, now);
  }

  public ShellJob start(Instant now) {
    if (status != ShellJobStatus.READY || cancelReason != null) {
      throw new IllegalStateException("only an uncancelled READY shell job may start");
    }
    if (!deadlineAt.isAfter(now)) {
      throw new IllegalArgumentException("deadline must follow start");
    }
    return copy(ShellJobStatus.RUNNING, null, null, now, null, deadlineAt, now);
  }

  public ShellJob finish(ShellJobStatus terminal, String result, Instant now) {
    if (!terminal.terminal() || status.terminal() || !status.canTransitionTo(terminal)) {
      throw new IllegalStateException("invalid shell job terminal transition");
    }
    if (cancelReason != null && terminal != ShellJobStatus.UNKNOWN) {
      terminal = ShellJobStatus.CANCELLED;
    }
    return copy(terminal, cancelReason, result, startedAt, now, deadlineAt, now);
  }

  /** 仅由真实进程终态调用；取消意图优先，非零退出码为 FAILED。 */
  public ShellJob exited(int exitCode, boolean timedOut, String result, Instant now) {
    return finish(
        timedOut
            ? ShellJobStatus.TIMED_OUT
            : exitCode == 0 ? ShellJobStatus.SUCCEEDED : ShellJobStatus.FAILED,
        result,
        now);
  }

  /** 终态回执已在同一事务投递给所属线程；只记录一次。 */
  public ShellJob delivered(long commandSequence, Instant now) {
    if (!status.terminal() || deliveryCommandSequence != null) {
      throw new IllegalStateException("only an undelivered terminal shell job can be delivered");
    }
    return new ShellJob(
        id,
        threadId,
        turnStartEntryId,
        environmentId,
        toolCallId,
        title,
        request,
        status,
        cancelReason,
        result,
        commandSequence,
        createdAt,
        now,
        startedAt,
        endedAt,
        deadlineAt);
  }

  public void validateUpdateFrom(ShellJob previous) {
    if (!id.equals(previous.id)
        || !threadId.equals(previous.threadId)
        || !turnStartEntryId.equals(previous.turnStartEntryId)
        || !environmentId.equals(previous.environmentId)
        || !Objects.equals(toolCallId, previous.toolCallId)
        || !title.equals(previous.title)
        || !JsonValues.readTree(request).equals(JsonValues.readTree(previous.request))
        || !createdAt.equals(previous.createdAt)
        || !deadlineAt.equals(previous.deadlineAt)
        || !previous.status.canTransitionTo(status)
        || previous.status == ShellJobStatus.READY
            && status == ShellJobStatus.RUNNING
            && previous.cancelReason != null
        || previous.cancelReason != null && cancelReason != previous.cancelReason
        || previous.startedAt != null
            && status != ShellJobStatus.READY
            && (!previous.startedAt.equals(startedAt)
                || !Objects.equals(previous.deadlineAt, deadlineAt))
        || previous.status.terminal()
            && (status != previous.status
                || !Objects.equals(cancelReason, previous.cancelReason)
                || !sameJson(result, previous.result)
                || !Objects.equals(endedAt, previous.endedAt))
        || previous.deliveryCommandSequence != null
            && !Objects.equals(previous.deliveryCommandSequence, deliveryCommandSequence)) {
      throw new IllegalArgumentException(
          "shell job update changes frozen facts or violates transition");
    }
  }

  private static boolean sameJson(String left, String right) {
    return left == null || right == null
        ? left == right
        : JsonValues.readTree(left).equals(JsonValues.readTree(right));
  }

  public JobView toJobView() {
    JobStatus projected =
        switch (status) {
          case READY, RUNNING -> cancelReason == null ? JobStatus.RUNNING : JobStatus.STOPPING;
          case SUCCEEDED -> JobStatus.COMPLETED;
          case FAILED -> JobStatus.FAILED;
          case TIMED_OUT -> JobStatus.TIMED_OUT;
          case CANCELLED -> JobStatus.CANCELLED;
          case UNKNOWN -> JobStatus.UNKNOWN;
        };
    return new JobView(
        id.toString(),
        JobKind.SHELL,
        projected,
        title,
        toolCallId,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        startedAt == null ? createdAt : startedAt,
        deadlineAt,
        endedAt,
        !status.terminal() && cancelReason == null);
  }

  private ShellJob copy(
      ShellJobStatus state,
      ShellJobCancelReason reason,
      String output,
      Instant started,
      Instant ended,
      Instant deadline,
      Instant now) {
    return new ShellJob(
        id,
        threadId,
        turnStartEntryId,
        environmentId,
        toolCallId,
        title,
        request,
        state,
        reason,
        output,
        deliveryCommandSequence,
        createdAt,
        now,
        started,
        ended,
        deadline);
  }
}
