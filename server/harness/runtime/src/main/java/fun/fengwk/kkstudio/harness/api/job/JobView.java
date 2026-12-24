package fun.fengwk.kkstudio.harness.api.job;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一个后台任务的读取投影。
 *
 * <p>可空字段表示执行方没有提供该信息，不能用 0 或占位文本代替。
 *
 * @param jobId 云端为发起它的工具调用 ID，本地为本机程序的任务 ID
 * @param toolCallId 发起它的工具调用；无法关联时为 null
 * @param model 非 Builtin 模型显示的模型名称或标识
 * @param modelIdentity Builtin 模型的冻结身份，用于按当前目录解析显示名
 * @param activity 当前动作的单行说明
 * @param childThreadId 云端子任务的子 Thread；其他任务为 null
 * @param stoppable 能否单独停止
 */
public record JobView(
    String jobId,
    JobKind kind,
    JobStatus status,
    String title,
    String toolCallId,
    String model,
    String modelIdentity,
    String activity,
    Integer waitingJobs,
    Integer turns,
    Integer toolCalls,
    UUID childThreadId,
    Instant startedAt,
    Instant deadlineAt,
    Instant endedAt,
    boolean stoppable) {

  private static final int MAX_TEXT = 200;

  public JobView {
    if (jobId == null || jobId.isBlank()) {
      throw new IllegalArgumentException("jobId must not be blank");
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(status, "status");
    if (title == null || title.isBlank() || title.length() > MAX_TEXT) {
      throw new IllegalArgumentException("title must be nonblank and at most 200 characters");
    }
    if (activity != null && activity.length() > MAX_TEXT) {
      throw new IllegalArgumentException("activity must be at most 200 characters");
    }
    if (waitingJobs != null && waitingJobs < 0) {
      throw new IllegalArgumentException("waitingJobs must be non-negative");
    }
    if ((turns != null && turns < 0) || (toolCalls != null && toolCalls < 0)) {
      throw new IllegalArgumentException("job counts must not be negative");
    }
    Objects.requireNonNull(startedAt, "startedAt");
    if (status.isTerminal() != (endedAt != null)) {
      throw new IllegalArgumentException("endedAt is present iff the job has ended");
    }
  }
}
