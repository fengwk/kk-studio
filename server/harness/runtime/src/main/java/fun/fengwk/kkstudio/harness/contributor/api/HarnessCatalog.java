package fun.fengwk.kkstudio.harness.contributor.api;

import fun.fengwk.kkstudio.harness.tool.ToolVisibility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** 进程内固定的不可变工具目录：保留给定工具顺序，只校验模型可见工具名不重复。 */
public final class HarnessCatalog {

  private final List<ToolContribution> tools;
  private final List<ToolContribution> selectableTools;
  private final Map<String, ToolContribution> toolsByName;

  public HarnessCatalog(List<ToolContribution> tools) {
    this.tools = List.copyOf(Objects.requireNonNull(tools, "tools"));
    List<ToolContribution> selectables = new ArrayList<>();
    Map<String, ToolContribution> byName = new LinkedHashMap<>();
    for (ToolContribution tool : this.tools) {
      String name = tool.definition().descriptor().name();
      if (byName.putIfAbsent(name, tool) != null) {
        throw new IllegalStateException("duplicate tool name: " + name);
      }
      if (tool.definition().visibility() == ToolVisibility.SELECTABLE) {
        selectables.add(tool);
      }
    }
    this.selectableTools = List.copyOf(selectables);
    this.toolsByName = Map.copyOf(byName);
  }

  /** 全部工具（含内部工具），顺序与构造列表一致。 */
  public List<ToolContribution> tools() {
    return tools;
  }

  /** 返回 SELECTABLE 工具列表，顺序与构造列表一致。 */
  public List<ToolContribution> selectableTools() {
    return selectableTools;
  }

  /** 按模型可见工具名查找工具。 */
  public Optional<ToolContribution> findTool(String modelName) {
    Objects.requireNonNull(modelName, "modelName");
    return Optional.ofNullable(toolsByName.get(modelName));
  }
}
