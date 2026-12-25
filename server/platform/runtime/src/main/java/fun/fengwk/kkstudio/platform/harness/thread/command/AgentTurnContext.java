package fun.fengwk.kkstudio.platform.harness.thread.command;

import fun.fengwk.kkstudio.harness.api.history.SubagentBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.harness.task.CurrentEnvironmentContext;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 一次 Turn 规划中与执行模型无关的 Agent 目录快照。
 *
 * <p>Agent definition/config、当前 Environment、Subagent bindings、工具 bindings 与最终 system sections
 * 都来自同一份已租用 catalog 快照；system 指令由命名段落按自然键顺序拼接。Builtin 规划只在这份快照上解析模型、缓存与预算；这里不包含任何 Provider 或
 * ModelRequestSpec 事实。
 */
public record AgentTurnContext(
    Agent agent,
    List<String> tools,
    List<String> subagents,
    CurrentEnvironmentContext currentEnvironment,
    List<SubagentBinding> subagentBindings,
    List<ToolBinding> toolBindings,
    Map<String, String> systemSections) {

  public AgentTurnContext {
    agent = Objects.requireNonNull(agent, "agent");
    tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
    subagents = List.copyOf(Objects.requireNonNull(subagents, "subagents"));
    currentEnvironment = Objects.requireNonNull(currentEnvironment, "currentEnvironment");
    subagentBindings = List.copyOf(Objects.requireNonNull(subagentBindings, "subagentBindings"));
    toolBindings = List.copyOf(Objects.requireNonNull(toolBindings, "toolBindings"));
    systemSections =
        Collections.unmodifiableMap(
            new TreeMap<>(Objects.requireNonNull(systemSections, "systemSections")));
  }
}
