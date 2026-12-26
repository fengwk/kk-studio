package fun.fengwk.kkstudio.web.runtime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;

import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;

import java.time.Clock;
import java.time.Duration;

/** 插件能力的组合根：{@link PluginCatalogRuntime} 拥有有界的用户插件实例缓存。 */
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
      @Value("${kk-studio.plugins.cache.max-entries:128}") int maxEntries,
      @Value("${kk-studio.plugins.cache.idle-timeout:PT5M}") String idleTimeout) {
    return new PluginCatalogRuntime(
        registry,
        repository,
        contextFactory::create,
        maxEntries,
        DurationStyle.detectAndParse(idleTimeout),
        Clock.systemUTC());
  }

  @Bean(destroyMethod = "close")
  public PluginCatalogIdleReaper pluginCatalogIdleReaper(PluginCatalogRuntime runtime) {
    return new PluginCatalogIdleReaper(runtime, IDLE_REAP_INTERVAL);
  }
}
