package fun.fengwk.kkstudio.platform.pluginhost.service;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;

/** 按插件读取工具定义和执行调用；实例仅在快照租用期间使用。 */
public final class PluginToolService {

  private final PluginCatalogRuntime runtime;

  public PluginToolService(PluginCatalogRuntime runtime) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
  }

  /** 按声明顺序列出当前工具；未安装或未贡献工具时返回空列表。 */
  public List<PluginTool.Definition> list(UUID actorUserId, String pluginId) {
    var acquired = acquire(actorUserId, pluginId);
    if (acquired == null) {
      return List.of();
    }
    try (var lease = acquired) {
      return lease.snapshot().pluginTools(pluginId).stream().map(PluginTool::definition).toList();
    }
  }

  /** 找不到指定插件的工具时抛出 NoSuchElementException；不跨插件查找或重试。 */
  public PluginTool.Result execute(
      UUID actorUserId, String pluginId, String toolName, PluginTool.Request request)
      throws InterruptedException {
    Objects.requireNonNull(toolName, "toolName");
    Objects.requireNonNull(request, "request");
    var acquired = acquire(actorUserId, pluginId);
    if (acquired == null) {
      throw new NoSuchElementException("plugin tool not found");
    }
    try (var lease = acquired) {
      for (PluginTool tool : lease.snapshot().pluginTools(pluginId)) {
        if (tool.definition().name().equals(toolName)) {
          return tool.execute(request);
        }
      }
      throw new NoSuchElementException("plugin tool not found");
    }
  }

  private PluginCatalogRuntime.Lease acquire(UUID actorUserId, String pluginId) {
    Objects.requireNonNull(pluginId, "pluginId");
    try {
      return runtime.acquire(actorUserId, pluginId);
    } catch (DomainException error) {
      if (error.code() == DomainErrorCode.NOT_FOUND) {
        return null;
      }
      throw error;
    }
  }
}
