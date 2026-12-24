package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.platform.catalog.dto.HarnessExecutionSelectionDTO;

/**
 * 单个 Entry branch 的设置快照。
 *
 * <p>wire 顺序显式冻结为声明顺序，完整快照要求可空字段总是显式出现。
 */
@Data
@JsonPropertyOrder({"agentId", "agentName", "driver", "execution", "modelName", "variant"})
public class HarnessBranchSettingsDTO {
  /** 冻结执行身份对应的环境名；内置 Agent 为 null。 */
  private @Nullable String agentEnvironmentName;

  /** 当前 Agent ID。 */
  private String agentId;

  /** 当前 Agent 名称；Agent 已删除时为空。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String agentName;

  /** 当前执行方式：{@code builtin} 或 {@code local}；Agent 已删除且未另选模型时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String driver;

  /** 用户显式另选的执行选择；未另选时为空。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable HarnessExecutionSelectionDTO execution;

  /** 当前实际生效模型的目录名称；Builtin 按模型 ID 解析，Local 为模型名；未设置或模型已删除时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String modelName;

  /** 当前实际生效的变体；Builtin 为 variant，Local 为 effort；未设置时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String variant;
}
