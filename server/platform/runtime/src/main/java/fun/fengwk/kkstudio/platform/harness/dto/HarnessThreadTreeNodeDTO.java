package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;

import java.time.Instant;

/**
 * 一条执行树节点的最小投影。
 *
 * <p>只暴露父子关系、名称、当前模型、运行状态和当前 head 路径上的累计计数。不包含 Entry、Command、Tool 参数或结果。 {@code parentThreadId} 与
 * {@code outcome} 必须显式输出 null，避免根节点和未结束节点被当成字段缺失。
 */
@Data
public class HarnessThreadTreeNodeDTO {
  /** 冻结执行身份对应的环境名；内置 Agent 为 null。 */
  private @Nullable String agentEnvironmentName;

  /** Thread 主键：canonical UUID string。 */
  private String threadId;

  /** 当前持久化 head Entry：canonical UUID string。 */
  private String headEntryId;

  /** Thread durable invalidation version，适用于树节点差量游标。 */
  private long version;

  /** 当前 open turn 或已接受待处理命令的 Actor；空闲时显式 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String currentActorId;

  /** Thread 创建时确定的用途。 */
  private ThreadKind kind;

  /** 不可变执行父 Thread；根节点为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String parentThreadId;

  /** 服务端权威展示名。 */
  private String name;

  /** 当前 head 路径生效的 Agent ID。 */
  private String agentId;

  /** 当前 head 路径生效的 Agent 当前名称。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String agentName;

  /** 当前执行方式：{@code builtin} 或 {@code local}；Agent 已删除且未另选模型时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String driver;

  /** 当前 head 路径生效的显式执行选择。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable HarnessExecutionSelectionDTO execution;

  /** 当前 head 路径实际生效模型的目录名称；Builtin 按模型 ID 解析，Local 为模型名；未设置或模型已删除时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String modelName;

  /** 当前 head 路径实际生效的变体；Builtin 为 variant，Local 为 effort；未设置时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String variant;

  /** Runtime 运行状态：{@code RUNNING / EXIT_PENDING / WAITING / IDLE}。 */
  private ThreadRuntimeStatus status;

  /** 持久执行控制：{@code RUNNABLE} 或 {@code STOPPED}。 */
  private ThreadExecutionControl executionControl;

  /** 当前 root-to-head 的模型工作轮数，不含 COMPACTION 与 STOP。 */
  private int turnCount;

  /** 当前 root-to-head 上 ASSISTANT MESSAGE 的 ToolCall 数量。 */
  private int toolCallCount;

  /** 仅 IDLE 且当前 head 为 TURN_END 时的 outcome；其它为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable TurnEndOutcome outcome;

  /** Thread 最后更新时间（UTC Instant）。 */
  private Instant updatedAt;
}
