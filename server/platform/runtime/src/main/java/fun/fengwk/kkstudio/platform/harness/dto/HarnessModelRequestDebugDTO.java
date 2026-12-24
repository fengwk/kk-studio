package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/** Thread Debug 的只读请求摘要。配置所有者身份来自当前开放回合的冻结事实。 */
@Data
public class HarnessModelRequestDebugDTO {

  /** 预览生成时间。 */
  private Instant generatedAt;

  /** 本次预览使用的 branch model 选择。 */
  private HarnessModelSelectionDTO model;

  /** branch 当前选择的 Environment 名；未选择时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String environmentName;

  /** planning 失败的稳定错误码；成功时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String planningError;

  /** 仅配置所有者可见的结构摘要；不带消息正文或原生诊断。 */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private @Nullable JsonNode historySummary;
}
