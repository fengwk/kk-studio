package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.job.JobSource;
import fun.fengwk.kkstudio.harness.api.job.JobStatus;

import java.time.Instant;

/** 当前执行中一个未结束的后台任务；执行方没有提供的信息显式为 null。 */
@Data
public class HarnessJobDTO {

  /** 任务 ID：云端为工具调用 ID，本地为本机程序的任务 ID。 */
  private String jobId;

  private JobSource source;

  /** 任务类型。 */
  private JobKind kind;

  /** 任务状态。 */
  private JobStatus status;

  /** 展示标题。 */
  private String title;

  /** 发起它的工具调用。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String toolCallId;

  /** 执行任务的 Agent 名称。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String agent;

  /** 执行任务的模型。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String model;

  /** 当前动作的单行说明。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String activity;

  /** 子线程活动判定为 WAITING 时的直接后台任务数（未完成通知子 Join 与未完成后台 Shell），非 WAITING 或无后台工作时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Integer waitingJobs;

  /** 自源命令 applied Entry（含）至子 Thread head 的 INPUT / CONTINUATION 工作轮数。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Integer turns;

  /** 同一范围内 ASSISTANT 消息发起的工具调用数。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Integer toolCalls;

  /** 云端子任务的子 Thread。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String childThreadId;

  /** 开始时间（UTC Instant）。 */
  private Instant startedAt;

  /** 到期时间（UTC Instant）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Instant deadlineAt;

  /** 能否单独停止。 */
  private boolean stoppable;
}
