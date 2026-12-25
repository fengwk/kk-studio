package fun.fengwk.kkstudio.harness.contributor.api;

import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.util.Objects;

/**
 * 目录中的一项工具。
 *
 * @param definition 模型可见的工具定义（描述与可见性）
 * @param tool 可执行工具实现
 */
public record ToolContribution(AgentToolDefinition definition, Tool tool) {

  public ToolContribution {
    definition = Objects.requireNonNull(definition, "definition");
    tool = Objects.requireNonNull(tool, "tool");
  }

  /** 以工具自身的 descriptor 与给定可见性构造目录项。 */
  public static ToolContribution of(Tool tool, ToolVisibility visibility) {
    Tool checked = Objects.requireNonNull(tool, "tool");
    return new ToolContribution(new AgentToolDefinition(checked.descriptor(), visibility), checked);
  }
}
