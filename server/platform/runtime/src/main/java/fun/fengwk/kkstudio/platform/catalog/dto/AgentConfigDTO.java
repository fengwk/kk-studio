package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;

import java.util.List;
import java.util.UUID;

/**
 * Agent 工具与委派选择的类型化投影。
 *
 * <p>{@code environmentId} 位于顶层：Local Agent 必填，Builtin Agent 为 null；{@code tools} 使用有序、唯一的模型可见 tool
 * name；{@code subagents} 只接受短名。
 */
@Data
public class AgentConfigDTO {

  /** Local Agent 绑定的 Environment UUID；Builtin Agent 为 null。 */
  private UUID environmentId;

  /** 可选模型可见 tool name 列表；只允许选择离线 catalog 中的可选择工具，元素按声明顺序且不可重复。 */
  private List<String> tools;

  /** 当前 Agent 可委派的子代理名称 allowlist；元素须为非空白短名、去重、≤64 字符。 */
  private List<String> subagents;
}
