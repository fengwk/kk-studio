package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.settings.SystemNetworkConfiguration;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.net.ProxySelector;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 宿主组合根的代理装配顺序回归：{@link PluginCatalogConfiguration#pluginCatalogRuntime} 必须在 {@code
 * systemProxySelector} 安装之后才构建插件实例。
 *
 * <p>不加载 ComfyUI/H3，仅使用真实目录组合根、真实全局代理和探测插件；仓储替身替代与装配顺序无关的持久化。
 */
@ResourceLock("jvm-proxy-selector")
class PluginCatalogProxyOrderingTest {

  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  @Test
  void pluginCatalogRuntimeIsBuiltAfterTheSystemProxySelectorIsInstalled() {
    ProxySelector original = ProxySelector.getDefault();
    AtomicReference<ProxySelector> observed = new AtomicReference<>();
    SystemSettingsSnapshot settings = mock(SystemSettingsSnapshot.class);
    PluginCredentialStore credentialStore = mock(PluginCredentialStore.class);
    PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
    when(settings.get()).thenReturn(SystemSettingsTestFixture.DEFAULT);
    when(credentialStore.scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class)))
        .thenReturn(credentialAccess);
    new ApplicationContextRunner()
        .withUserConfiguration(PluginCatalogConfiguration.class)
        .withBean(
            PluginRegistry.class, () -> new PluginRegistry(List.of(new ProbePlugin(observed))))
        .withBean(
            PluginContextFactory.class,
            () ->
                new PluginContextFactory(
                    credentialStore,
                    mock(PluginResourceGateway.class),
                    () -> mock(PluginPromptTasks.class),
                    mock(PluginPromptResources.class)))
        .withBean(
            PluginConfigurationRepository.class,
            () -> PluginConfigurationFakes.repository(ProbePlugin.PLUGIN_ID))
        // 后注册 selector，使顺序保证来自宿主声明的依赖，而非 Bean 注册顺序。
        .withBean(
            "systemProxySelector",
            ProxySelector.class,
            () -> new SystemNetworkConfiguration().systemProxySelector(settings))
        .run(
            context -> {
              assertNull(context.getStartupFailure());
              assertArrayEquals(
                  new String[] {"systemProxySelector"},
                  context.getBeanFactory().getBeanDefinition("pluginCatalogRuntime").getDependsOn(),
                  "宿主组合根必须显式声明运行期 owner 依赖 systemProxySelector");

              ProxySelector installed = context.getBean("systemProxySelector", ProxySelector.class);

              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertNotNull(observed.get(), "the plugin instance must be created for its owner");
                assertSame(
                    installed, observed.get(), "the plugin instance must use the installed proxy");
                PluginCatalogSnapshot snapshot = lease.snapshot();
                assertTrue(
                    snapshot.configuredPlugins().stream()
                        .anyMatch(
                            configured ->
                                configured.descriptor().pluginId().equals(ProbePlugin.PLUGIN_ID)));
              }
            });

    assertEquals(original, ProxySelector.getDefault(), "组合根关闭后必须归还此前的默认代理");
    verify(credentialStore, atLeastOnce())
        .scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class));
    verifyNoMoreInteractions(credentialStore);
    verifyNoInteractions(credentialAccess);
  }

  /** 只记录 configure 期默认代理的安装定义，不贡献任何两域能力。 */
  static final class ProbePlugin implements Plugin {

    static final String PLUGIN_ID = "proxy-probe";

    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema("proxy probe configuration", Map.of(), Set.of(), false),
            "{}",
            Map.of());

    private final AtomicReference<ProxySelector> observedProxy;

    private ProbePlugin(AtomicReference<ProxySelector> observedProxy) {
      this.observedProxy = observedProxy;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "Proxy Probe", "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      observedProxy.set(ProxySelector.getDefault());
      return new PluginInstance() {
        @Override
        public <T> List<T> contributions(Class<T> type) {
          return List.of();
        }

        @Override
        public void close() {}
      };
    }
  }
}
