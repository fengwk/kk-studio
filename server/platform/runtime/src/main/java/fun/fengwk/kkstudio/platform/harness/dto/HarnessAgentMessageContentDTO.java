package fun.fengwk.kkstudio.platform.harness.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import org.jspecify.annotations.Nullable;

/**
 * 公共 Assistant 输出内容单元。
 *
 * <p>已完成的文本、思考片段与本机程序的工具调用进入公共快照；类型与 Entry payload 中的 durable content discriminator 保持一致。
 */
@Data
public class HarnessAgentMessageContentDTO {

  /** 内容类型：{@code text}、{@code thinking} 或 {@code tool}。 */
  private Type type;

  /** 已完成片段文本；{@code text} 与 {@code thinking} 必填。 */
  private @Nullable String text;

  /** 本机程序的工具调用；仅 {@code tool} 必填。 */
  private @Nullable HarnessActiveToolDTO tool;

  /** 助手可见内容类型；wire 使用小写。 */
  public enum Type {
    @JsonProperty("text")
    TEXT,
    @JsonProperty("thinking")
    THINKING,
    @JsonProperty("tool")
    TOOL
  }
}
