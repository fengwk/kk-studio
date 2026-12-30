package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginCapability;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginMcpServer;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * 一次 configure 出的 Plugin 快照：每个已安装 Plugin 的实例与工具。
 *
 * <p>快照是插件实例的唯一所有者：构建失败时回收已创建的实例，{@link #close()} 幂等且按逆序释放；单个实例关闭失败不阻断其它实例回收。
 */
@Slf4j
public final class PluginCatalogSnapshot implements AutoCloseable {

  private final List<ConfiguredPlugin> configuredPlugins;
  private final Map<String, List<PluginTool>> toolsByPlugin;
  private final Map<String, McpService> mcpByPlugin;

  private final Object lifecycleLock = new Object();
  private boolean closed;
  private boolean borrowed;

  private PluginCatalogSnapshot(
      List<ConfiguredPlugin> configuredPlugins,
      Map<String, List<PluginTool>> toolsByPlugin,
      Map<String, McpService> mcpByPlugin) {
    this.configuredPlugins = configuredPlugins;
    this.toolsByPlugin = Map.copyOf(toolsByPlugin);
    this.mcpByPlugin = Map.copyOf(mcpByPlugin);
  }

  /**
   * 按每个已安装 Plugin 的当前配置装配一次快照。
   *
   * @param configurations 必须覆盖全部已安装 pluginId
   * @param contexts 按插件及解析后的配置提供 scoped {@link PluginContext}
   * @throws IllegalStateException 配置缺失、configure 失败或工具校验失败时（只带 stage 与 pluginId）
   */
  public static PluginCatalogSnapshot build(
      PluginRegistry registry,
      Map<String, PluginConfig> configurations,
      BiFunction<Plugin, PluginConfig, PluginContext> contexts) {
    List<ConfiguredPlugin> configured = new ArrayList<>();
    Map<String, List<PluginTool>> toolsByPlugin = new LinkedHashMap<>();
    Map<String, McpService> mcpByPlugin = new LinkedHashMap<>();
    String stage = "configure";
    String activeId = null;
    try {
      for (Plugin plugin : registry.plugins()) {
        activeId = plugin.descriptor().pluginId();
        stage = "configure";
        plugin.configurationSchema().requireDeclaredSecrets(plugin.authenticationSpec());
        PluginConfig stored = configurations.get(activeId);
        if (stored == null) {
          throw new IllegalStateException("plugin configuration is missing");
        }
        PluginConfig config =
            new PluginConfig(
                stored.revision(), plugin.configurationSchema().resolveValues(stored.valuesJson()));
        PluginContext context = contexts.apply(plugin, config);
        PluginInstance instance =
            Objects.requireNonNull(plugin.configure(config, context), "plugin configure result");
        ConfiguredPlugin entry =
            new ConfiguredPlugin(plugin.descriptor(), config, instance, context.credentialAccess());
        configured.add(entry);
        stage = "collect-tools";
        List<PluginCapability> capabilities = List.copyOf(instance.capabilities());
        List<PluginTool> tools =
            capabilities.stream()
                .filter(PluginTool.class::isInstance)
                .map(PluginTool.class::cast)
                .toList();
        Set<String> names = new LinkedHashSet<>();
        collectToolNames(tools, names);
        toolsByPlugin.put(activeId, tools);
        for (var capability : capabilities) {
          if (capability instanceof PluginMcpServer server) {
            var service = new McpService(server.description(), server.tools());
            collectToolNames(service.tools(), names);
            if (mcpByPlugin.putIfAbsent(activeId, service) != null) {
              throw new IllegalStateException("multiple MCP servers from one plugin");
            }
          }
        }
      }
      stage = "catalog";
      activeId = null;
      return new PluginCatalogSnapshot(List.copyOf(configured), toolsByPlugin, mcpByPlugin);
    } catch (RuntimeException error) {
      log.warn(
          "Plugin catalog snapshot build failed at stage {} for plugin {}: {}",
          stage,
          activeId,
          error.getClass().getSimpleName());
      closeAll(configured);
      // 原始异常可能携带插件或上游返回的敏感细节，只暴露阶段与 pluginId，不挂接 cause。
      String suffix = activeId == null ? "" : " pluginId=" + activeId;
      throw new IllegalStateException(
          "Plugin catalog snapshot build failed: stage=" + stage + suffix);
    } catch (Error fatal) {
      try {
        closeAll(configured);
      } catch (Error ignored) {
        // 原始致命错误优先，回收期的次要错误不替代它。
      }
      throw fatal;
    }
  }

  /** 组合只读目录；实例由调用方持有的各插件租约管理。 */
  static PluginCatalogSnapshot combine(List<PluginCatalogSnapshot> plugins) {
    List<ConfiguredPlugin> configured = new ArrayList<>();
    Map<String, List<PluginTool>> tools = new LinkedHashMap<>();
    Map<String, McpService> mcp = new LinkedHashMap<>();
    for (PluginCatalogSnapshot plugin : plugins) {
      configured.addAll(plugin.configuredPlugins);
      tools.putAll(plugin.toolsByPlugin);
      mcp.putAll(plugin.mcpByPlugin);
    }
    var view = new PluginCatalogSnapshot(List.copyOf(configured), tools, mcp);
    view.borrowed = true;
    return view;
  }

  /** 按安装顺序排列的已配置 Plugin。 */
  public List<ConfiguredPlugin> configuredPlugins() {
    return configuredPlugins;
  }

  /** 按声明顺序读取某插件冻结的工具；实例只在当前快照的租用期间可执行。 */
  public List<PluginTool> pluginTools(String pluginId) {
    return toolsByPlugin.getOrDefault(pluginId, List.of());
  }

  public Optional<McpService> mcpService(String pluginId) {
    return Optional.ofNullable(mcpByPlugin.get(pluginId));
  }

  private static void collectToolNames(List<PluginTool> tools, Set<String> names) {
    for (var tool : tools) {
      if (!names.add(tool.definition().name())) {
        throw new IllegalStateException("duplicate plugin tool name");
      }
    }
  }

  public record McpService(String description, List<PluginTool> tools) {
    public McpService {
      Objects.requireNonNull(description, "description");
      tools = List.copyOf(tools);
    }
  }

  @Override
  public void close() {
    synchronized (lifecycleLock) {
      if (closed) {
        return;
      }
      closed = true;
    }
    if (!borrowed) {
      closeAll(configuredPlugins);
    }
  }

  /** 逆序关闭全部实例；单个实例失败不阻断其余回收，首个致命错误在全部回收后抛出。 */
  private static void closeAll(List<ConfiguredPlugin> plugins) {
    Error fatal = null;
    for (int index = plugins.size() - 1; index >= 0; index--) {
      ConfiguredPlugin plugin = plugins.get(index);
      try {
        plugin.instance().close();
      } catch (RuntimeException error) {
        log.warn(
            "Plugin instance close failed for {}: {}",
            plugin.descriptor().pluginId(),
            error.getClass().getName());
      } catch (Error error) {
        if (fatal == null) {
          fatal = error;
        }
      }
    }
    if (fatal != null) {
      throw fatal;
    }
  }

  /** 一次配置产出的、由本快照拥有的运行期实例。 */
  public record ConfiguredPlugin(
      PluginDescriptor descriptor,
      PluginConfig config,
      PluginInstance instance,
      PluginCredentialAccess credentials) {

    public ConfiguredPlugin {
      Objects.requireNonNull(descriptor, "descriptor");
      Objects.requireNonNull(config, "config");
      Objects.requireNonNull(instance, "instance");
      Objects.requireNonNull(credentials, "credentials");
    }
  }
}
