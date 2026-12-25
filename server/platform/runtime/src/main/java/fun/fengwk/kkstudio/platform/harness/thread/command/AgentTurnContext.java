package fun.fengwk.kkstudio.platform.harness.thread.command;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 一次 Turn 规划中与执行模型无关的 Agent 目录快照。
 *
 * <p>Subagent bindings、工具 bindings 与最终 system sections 都来自同一份已租用 catalog 快照；system 指令由命名段落按自然键顺序拼接。
 */
public record AgentTurnContext(
    List<SubagentBinding> subagentBindings,
    List<ToolBinding> toolBindings,
    Map<String, String> systemSections) {

  public AgentTurnContext {
    subagentBindings = List.copyOf(Objects.requireNonNull(subagentBindings, "subagentBindings"));
    toolBindings = List.copyOf(Objects.requireNonNull(toolBindings, "toolBindings"));
    systemSections =
        Collections.unmodifiableMap(
            new TreeMap<>(Objects.requireNonNull(systemSections, "systemSections")));
  }
}
