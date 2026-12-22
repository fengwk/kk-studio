package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import org.jspecify.annotations.Nullable;

import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;

/** 本机程序在当前步骤中发起的一次工具调用；结束后由历史记录接管。 */
@Data
public class HarnessActiveToolDTO {

  /** 本机程序的调用 ID。 */
  private String toolCallId;

  /** 本机程序的工具名。 */
  private String toolName;

  /** 渲染身份，与历史记录中的同名字段相同。 */
  private String rendererKey;

  /** 参数 JSON object 文本。 */
  private String argumentsJson;

  /** 终态；仍在运行时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable ToolResultStatus status;

  /** 结果文本；仍在运行时为 null。 */
  @JsonInclude(JsonInclude.Include.ALWAYS)
  private @Nullable String resultText;

  /** 归一动作等结构化信息，与历史记录中的 detailsJson 相同。 */
  private String detailsJson;
}
