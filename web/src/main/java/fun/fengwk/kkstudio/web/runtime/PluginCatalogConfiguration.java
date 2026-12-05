package fun.fengwk.kkstudio.web.runtime;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessContributor;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginFunctionNamesProjection;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginToolService;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * 插件能力的组合根：{@link PluginCatalogRuntime} 拥有宿主目录与有界的用户插件实例缓存。
 *
 * <p>每次租用根据数据库中的当前配置复用或构建实例，并冻结插件工具、宿主 Harness 目录与 Canvas 产品目录投影；{@link
 * PluginCanvasFunctionCatalogSource} 与插件管理面的函数名投影读取同一份已冻结视图。轻量生命周期任务只回收超时空闲的内存实例。
 */
@Configuration(proxyBeanMethods = false)
public class PluginCatalogConfiguration {

  /** 空闲实例回收周期；只操作内存，不执行目录或凭据数据库查询。 */
  static final Duration IDLE_REAP_INTERVAL = Duration.ofMinutes(1);

  /**
   * 唯一运行期所有者。
   *
   * <p>Plugin 实例在 configure 期构造的客户端隐式继承 JVM 默认代理，因此显式依赖 {@code systemProxySelector} 先完成安装。
   */
  @Bean(destroyMethod = "close")
  @DependsOn("systemProxySelector")
  public PluginCatalogRuntime pluginCatalogRuntime(
      PluginRegistry registry,
      PluginConfigurationRepository repository,
      PluginContextFactory contextFactory,
      ObjectProvider<HarnessContributor> contributors,
      ObjectProvider<CanvasFunctionAdapter> adapters,
      @Value("${kk-studio.plugins.cache.max-entries:128}") int maxEntries,
      @Value("${kk-studio.plugins.cache.idle-timeout:PT5M}") String idleTimeout) {
    List<CanvasFunctionAdapter> builtinAdapters = adapters.orderedStream().toList();
    return new PluginCatalogRuntime(
        registry,
        repository,
        contextFactory::create,
        contributors.orderedStream().toList(),
        snapshot -> PluginCanvasFunctionCatalog.from(snapshot, builtinAdapters),
        maxEntries,
        DurationStyle.detectAndParse(idleTimeout),
        Clock.systemUTC());
  }

  @Bean
  public PluginToolService pluginToolService(PluginCatalogRuntime runtime) {
    return new PluginToolService(runtime);
  }

  @Bean
  public PluginCanvasFunctionCatalogSource pluginCanvasFunctionCatalogSource(
      PluginCatalogRuntime runtime) {
    return new PluginCanvasFunctionCatalogSource(runtime);
  }

  /** 管理面只看已冻结目录中该插件贡献的函数名；平台不解释 Canvas 类型。 */
  @Bean
  public PluginFunctionNamesProjection canvasFunctionNamesProjection() {
    return PluginCanvasFunctionCatalog::functionNames;
  }

  @Bean(destroyMethod = "close")
  public PluginCatalogIdleReaper pluginCatalogIdleReaper(PluginCatalogRuntime runtime) {
    return new PluginCatalogIdleReaper(runtime, IDLE_REAP_INTERVAL);
  }
}
