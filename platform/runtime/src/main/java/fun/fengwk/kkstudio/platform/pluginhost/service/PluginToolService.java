package fun.fengwk.kkstudio.platform.pluginhost.service;

import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/** 按插件读取工具定义和执行调用；实例仅在快照租用期间使用。 */
public final class PluginToolService {

  private final PluginCatalogRuntime runtime;

  public PluginToolService(PluginCatalogRuntime runtime) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
  }

  /** 按声明顺序列出当前工具；未安装或未贡献工具时返回空列表。 */
  public List<PluginTool.Definition> list(String pluginId) {
    Objects.requireNonNull(pluginId, "pluginId");
    try (var lease = runtime.acquire()) {
      return lease.snapshot().pluginTools(pluginId).stream().map(PluginTool::definition).toList();
    }
  }

  /** 找不到指定插件的工具时抛出 NoSuchElementException；不跨插件查找或重试。 */
  public PluginTool.Result execute(String pluginId, String toolName, PluginTool.Request request)
      throws InterruptedException {
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(toolName, "toolName");
    Objects.requireNonNull(request, "request");
    try (var lease = runtime.acquire()) {
      for (PluginTool tool : lease.snapshot().pluginTools(pluginId)) {
        if (tool.definition().name().equals(toolName)) {
          return tool.execute(request);
        }
      }
      throw new NoSuchElementException("plugin tool not found");
    }
  }
}
