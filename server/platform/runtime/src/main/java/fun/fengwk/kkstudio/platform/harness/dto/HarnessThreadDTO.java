package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;

import java.time.Instant;

/**
 * HarnessThread 查询投影；实体 id 均为 canonical UUID string，{@code version} 为 durable snapshot
 * cursor（非负整数）。
 *
 * <p>{@code status} 直接来自 Thread 快照的本地 runtime 状态投影，只有四态（{@code RUNNING / EXIT_PENDING / WAITING /
 * IDLE}）， 不属于 durable 列，也不由调用方拼装；{@code executionControl} 是持久执行控制（{@code RUNNABLE / STOPPED}），与
 * {@code status} 正交；{@code branchSettings} 是 head Entry 分支的完整设置快照。
 *
 * <p>{@code parentThreadId} 是该 Thread 不可变执行父关系的展示投影（根 Thread 为 null）；它只表达执行关系，Session 历史仍然按 Entry
 * 路径读取，不因父关系而混入其他 Thread 的对话。
 */
@Data
public class HarnessThreadDTO {
  /** 冻结执行身份对应的环境名；内置 Agent 为 null。 */
  private @Nullable String agentEnvironmentName;

  /** Thread 主键：canonical UUID string。 */
  private String threadId;

  /** 执行父 Thread（根 Thread 为 null）：canonical UUID string。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String parentThreadId;

  /** Thread 的必需非空展示名称（服务端权威值）；主展示文本，绝不回退为 id。 */
  private String name;

  /** 当前 Session 主键（由 head Entry 派生）：canonical UUID string。 */
  private String sessionId;

  /** 当前 head Entry：canonical UUID string。 */
  private String headEntryId;

  /** 不可变执行根：canonical UUID string；执行根指向自身。 */
  private String rootThreadId;

  /** 执行根的 YOLO 开关；子代理恒为 false，其有效值取自执行根。 */
  private boolean yoloEnabled;

  /** 已分配的 command sequence 高水位 +1（strict positive integer）。 */
  private Long nextCommandSequence;

  /** PostgreSQL authoritative durable projection cursor (non-negative bigint)。 */
  private Long version;

  /** 展示状态（派生）：{@code RUNNING / EXIT_PENDING / WAITING / IDLE}。只描述该 Thread 自身与直接委派，不递归整树。 */
  private ThreadRuntimeStatus status;

  /** 持久执行控制：{@code RUNNABLE} 或 {@code STOPPED}。 */
  private ThreadExecutionControl executionControl;

  /** head Entry 分支的完整设置快照。 */
  private HarnessBranchSettingsDTO branchSettings;

  /** 当前模型上下文上限；模型或 Agent 已不存在时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable Integer contextWindow;

  /** Thread 创建时间（UTC Instant）。 */
  private Instant createdAt;

  /** Thread 最后更新时间（UTC Instant）。 */
  private Instant updatedAt;
}
