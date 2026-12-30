package fun.fengwk.kkstudio.harness.api.job;

import fun.fengwk.kkstudio.common.number.DecimalLongs;

import java.time.Instant;
import java.util.Objects;

/**
 * 一个后台任务的读取投影。
 *
 * <p>可空字段表示执行方没有提供该信息，不能用 0 或占位文本代替。
 *
 * @param jobId 云端为发起它的工具调用 ID，本地为本机程序的任务 ID
 * @param toolCallId 发起它的工具调用；无法关联时为 null
 * @param model 本机程序上报的模型；云端子任务为 null，展示时取子 Thread 当前 Agent 的模型
 * @param activity 当前动作的单行说明
 * @param waitingJobs 子 Thread 活动判定为 WAITING 时的直接后台任务数（未完成通知子 Join 与未完成后台 Shell），其余为 null
 * @param turns 自源命令 applied Entry（含）至子 Thread head 的 INPUT / CONTINUATION TURN_START 数；未提供时为 null
 * @param toolCalls 同一范围内 ASSISTANT 消息发起的工具调用数；未提供时为 null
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
    String activity,
    Integer waitingJobs,
    Integer turns,
    Integer toolCalls,
    Long childThreadId,
    Instant startedAt,
    Instant deadlineAt,
    Instant endedAt,
    boolean stoppable,
    JobSource source) {

  public JobView {
    if (childThreadId != null && childThreadId <= 0) {
      throw new IllegalArgumentException("childThreadId must be positive");
    }
    if (jobId == null || jobId.isBlank()) {
      throw new IllegalArgumentException("jobId must not be blank");
    }
    Objects.requireNonNull(source, "source");
    if (source == JobSource.KK) {
      DecimalLongs.parsePositive(jobId, "jobId");
    }
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(status, "status");
    JobTitles.requireTitle(title);
    JobTitles.requireActivity(activity);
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
