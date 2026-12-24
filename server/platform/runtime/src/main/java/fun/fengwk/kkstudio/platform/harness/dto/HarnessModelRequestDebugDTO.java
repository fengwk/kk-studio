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

  /** 当前查看者拥有的开放回合可读取的结构摘要；没有开放回合或压缩摘要不可读取时为 null（required-nullable）。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable JsonNode historySummary;
}
