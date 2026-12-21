package fun.fengwk.kkstudio.platform.catalog.dto;

import lombok.Data;

import java.util.List;
import java.util.UUID;

/**
 * 持久化到 {@code agent.config} JSONB 列的 Agent 执行配置。
 *
 * <p>{@code environmentId} 位于顶层：Local Agent 必填，Builtin Agent 为 null；{@code tools} 使用有序、唯一的模型可见 tool
 * name；{@code skills} 使用有序、唯一的技能名称，不要求 Studio 目录存在；{@code subagents} 只接受短名。
 */
@Data
public class AgentConfigDTO {

  /** Local Agent 绑定的 Environment UUID；Builtin Agent 为 null。 */
  private UUID environmentId;

  /** 可选模型可见 tool name 列表；只允许选择离线 catalog 中的可选择工具，元素按声明顺序且不可重复。 */
  private List<String> tools;

  /** 选中的技能名称列表；按声明顺序且不可重复，技能由宿主运行时解析。 */
  private List<String> skills;

  /** 当前 Agent 可委派的子代理名称 allowlist；元素须为非空白短名、去重、≤64 字符。 */
  private List<String> subagents;
}
