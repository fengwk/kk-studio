package fun.fengwk.kkstudio.platform.harness.dto;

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
@JsonPropertyOrder({"agentName", "execution"})
public class HarnessBranchSettingsDTO {
  /** 执行身份或本地绑定对应的环境名；内置 Agent 为 null。 */
  private @Nullable String agentEnvironmentName;

  /** 必填 Agent definition 名（canonical text，≤128 字符）。 */
  private String agentName;

  /** 必填执行选择：driver 名 + driver-specific 设置。 */
  private HarnessExecutionSelectionDTO execution;
}
