package fun.fengwk.kkstudio.platform.pluginhost.catalog;

import lombok.extern.slf4j.Slf4j;

import fun.fengwk.kkstudio.harness.contributor.api.ContributorDescriptor;
import fun.fengwk.kkstudio.harness.contributor.api.ContributorId;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessContributor;
import fun.fengwk.kkstudio.harness.contributor.builtin.BuiltinHarnessContributor;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ToolProviderKind;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 一次 configure 出的 Plugin 快照：每个已安装 Plugin 的实例与工具，以及冻结的产品目录视图。宿主 Harness 工具目录只存在于独立宿主快照。
 *
 * <p>平台只拥有宿主快照中的 Harness 目录；插件配置快照与聚合插件视图不复制它。产品目录（例如 Canvas 的函数目录）由对应产品模块提供的 {@link Function}
 * 构建并冻结，平台随后只用 {@link #productCatalog(Class)} 按类型读取，不 import
 * 也不解释产品类型。因此每个产品只有一份已构建好的目录视图，租用快照的执行路径不会重复读取 adapter 定义。
 *
 * <p>快照是插件实例的唯一所有者：构建失败时回收已创建的实例，{@link #close()} 幂等且按逆序释放；单个实例关闭失败不阻断其它实例回收。
 */
@Slf4j
public final class PluginCatalogSnapshot implements AutoCloseable {

  private final List<ConfiguredPlugin> configuredPlugins;
  private final HostToolCatalog hostToolCatalog;

  private final Map<String, List<PluginTool>> toolsByPlugin;

  /** 构建期由产品目录投影一次性冻结，快照发布前完成赋值，此后只读。 */
  private Object productCatalog;

  private final Object lifecycleLock = new Object();
  private boolean closed;
  private boolean borrowed;

  private PluginCatalogSnapshot(
      List<ConfiguredPlugin> configuredPlugins,
      HostToolCatalog hostToolCatalog,
      Map<String, List<PluginTool>> toolsByPlugin) {
    this.configuredPlugins = configuredPlugins;
    this.hostToolCatalog = hostToolCatalog;
    this.toolsByPlugin = Map.copyOf(toolsByPlugin);
  }

  /**
   * 按每个已安装 Plugin 的当前配置装配一次快照；只有传入宿主 contributors 时才构建宿主工具目录。
   *
   * @param configurations 必须覆盖全部已安装 pluginId
   * @param contexts 按插件及解析后的配置提供 scoped {@link PluginContext}
   * @param builtins 宿主 Harness contributors；{@code null} 表示插件配置快照，不装配宿主工具目录
   * @param productCatalog 由产品模块提供的目录投影：输入是本次已配置好的快照，输出是该产品唯一冻结的目录视图
   * @throws IllegalStateException 配置缺失、configure 失败或任一目录（含产品目录）校验失败时（只带 stage 与 pluginId）
   */
  public static PluginCatalogSnapshot build(
      PluginRegistry registry,
      Map<String, PluginConfig> configurations,
      BiFunction<Plugin, PluginConfig, PluginContext> contexts,
      List<HarnessContributor> builtins,
      Function<PluginCatalogSnapshot, ?> productCatalog) {
    Objects.requireNonNull(productCatalog, "productCatalog");
    List<ConfiguredPlugin> configured = new ArrayList<>();
    Map<String, List<PluginTool>> toolsByPlugin = new LinkedHashMap<>();
    Map<ContributorId, ToolProviderDTO> providers = new LinkedHashMap<>();
    for (HarnessContributor builtin : builtins == null ? List.<HarnessContributor>of() : builtins) {
      ContributorDescriptor descriptor = builtin.descriptor();
      ToolProviderKind kind =
          BuiltinHarnessContributor.ID.equals(descriptor.id())
              ? ToolProviderKind.BUILTIN
              : ToolProviderKind.APP;
      providers.put(
          descriptor.id(), new ToolProviderDTO(kind, descriptor.id().value(), descriptor.name()));
    }
    String stage = "configure";
    String activeId = null;
    try {
      for (Plugin plugin : registry.plugins()) {
        activeId = plugin.descriptor().pluginId();
        stage = "configure";
        plugin.authenticationSpec().requireConsistentWith(plugin.authHandler());
        plugin.configurationSchema().requireDeclaredSecrets(plugin.authenticationSpec());
        PluginConfig stored = configurations.get(activeId);
        if (stored == null) {
          throw new IllegalStateException("plugin configuration is missing");
        }
        PluginConfig config =
            new PluginConfig(
                stored.revision(), plugin.configurationSchema().resolveValues(stored.valuesJson()));
        PluginInstance instance =
            Objects.requireNonNull(
                plugin.configure(config, contexts.apply(plugin, config)),
                "plugin configure result");
        ConfiguredPlugin entry = new ConfiguredPlugin(plugin.descriptor(), config, instance);
        configured.add(entry);
        stage = "collect-contributions";
        List<PluginTool> tools = List.copyOf(instance.contributions(PluginTool.class));
        Set<String> names = new LinkedHashSet<>();
        for (PluginTool tool : tools) {
          if (!names.add(tool.definition().name())) {
            throw new IllegalStateException("duplicate plugin tool name");
          }
        }
        toolsByPlugin.put(activeId, tools);
      }
      stage = "catalog";
      activeId = null;
      HostToolCatalog hostToolCatalog =
          builtins == null ? null : new HostToolCatalog(HarnessCatalog.from(builtins), providers);
      PluginCatalogSnapshot candidate =
          new PluginCatalogSnapshot(List.copyOf(configured), hostToolCatalog, toolsByPlugin);
      candidate.productCatalog =
          Objects.requireNonNull(productCatalog.apply(candidate), "product catalog view");
      return candidate;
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
  static PluginCatalogSnapshot combine(
      List<PluginCatalogSnapshot> plugins, Function<PluginCatalogSnapshot, ?> productCatalog) {
    List<ConfiguredPlugin> configured = new ArrayList<>();
    Map<String, List<PluginTool>> tools = new LinkedHashMap<>();
    for (PluginCatalogSnapshot plugin : plugins) {
      configured.addAll(plugin.configuredPlugins);
      tools.putAll(plugin.toolsByPlugin);
    }
    var view = new PluginCatalogSnapshot(List.copyOf(configured), null, tools);
    view.borrowed = true;
    view.productCatalog = Objects.requireNonNull(productCatalog.apply(view));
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

  /** 仅宿主工具目录快照可读取 Harness catalog；插件实例快照不持有该共享目录。 */
  public HarnessCatalog harnessCatalog() {
    return requireHostToolCatalog().harnessCatalog();
  }

  /** 构建期冻结的宿主 contributor 来源。 */
  public Map<ContributorId, ToolProviderDTO> providers() {
    return requireHostToolCatalog().providers();
  }

  private HostToolCatalog requireHostToolCatalog() {
    if (hostToolCatalog == null) {
      throw new IllegalStateException("plugin catalog snapshot has no host tool catalog");
    }
    return hostToolCatalog;
  }

  /**
   * 读取本次快照冻结的产品目录视图。
   *
   * @param type 产品目录视图类型
   * @throws IllegalStateException 本次快照的产品目录视图不是该类型时（装配错误，不是运行期分支）
   */
  public <T> T productCatalog(Class<T> type) {
    Objects.requireNonNull(type, "type");
    Object view = productCatalog;
    if (!type.isInstance(view)) {
      throw new IllegalStateException(
          "plugin catalog snapshot has no " + type.getSimpleName() + " product catalog");
    }
    return type.cast(view);
  }

  /** 每个 Plugin 当前应用的配置修订，用于判断是否需要重建。 */
  public Map<String, Long> revisions() {
    Map<String, Long> revisions = new LinkedHashMap<>();
    for (ConfiguredPlugin plugin : configuredPlugins) {
      revisions.put(plugin.descriptor().pluginId(), plugin.config().revision());
    }
    return revisions;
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

  /** Host-only Harness catalog used by the shared RuntimeToolCatalogSource path. */
  private record HostToolCatalog(
      HarnessCatalog harnessCatalog, Map<ContributorId, ToolProviderDTO> providers) {

    private HostToolCatalog {
      Objects.requireNonNull(harnessCatalog, "harnessCatalog");
      providers = Map.copyOf(providers);
    }
  }

  /** 一次配置产出的、由本快照拥有的运行期实例。 */
  public record ConfiguredPlugin(
      PluginDescriptor descriptor, PluginConfig config, PluginInstance instance) {

    public ConfiguredPlugin {
      Objects.requireNonNull(descriptor, "descriptor");
      Objects.requireNonNull(config, "config");
      Objects.requireNonNull(instance, "instance");
    }
  }
}
