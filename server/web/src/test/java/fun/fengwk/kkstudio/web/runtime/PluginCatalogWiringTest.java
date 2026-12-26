package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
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
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginFunctionNamesProjection;
import fun.fengwk.kkstudio.platform.pluginhost.configuration.PluginConfiguration;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;

import java.net.ProxySelector;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 组合根装配测试：唯一运行期所有者、绑在它上面的 Canvas 目录来源与空闲回收器，以及 context 关闭时的资源收敛。
 *
 * <p>这里不依赖任何静态目录 bean：目录只从 {@link PluginCatalogRuntime} 的租用读取，关闭后租用与空闲回收调度同时收敛。
 */
class PluginCatalogWiringTest {

  // 缺少资源网关时必须在启动阶段失败。
  @Test
  void failsAtStartupWithoutResourceGateway() {
    new ApplicationContextRunner()
        .withUserConfiguration(PluginConfiguration.class)
        .withBean(PluginCredentialRepository.class, () -> mock(PluginCredentialRepository.class))
        .withBean(
            PluginConfigurationRepository.class, () -> mock(PluginConfigurationRepository.class))
        .withBean(PluginAuthAttemptRepository.class, () -> mock(PluginAuthAttemptRepository.class))
        .withBean(PluginAgentDependencies.class, () -> mock(PluginAgentDependencies.class))
        .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
        .withBean(NotificationBus.class, () -> mock(NotificationBus.class))
        .withBean(PluginHttpClient.class, () -> mock(PluginHttpClient.class))
        .withBean(PluginCatalogRuntime.class, () -> mock(PluginCatalogRuntime.class))
        .withBean(
            PluginFunctionNamesProjection.class, () -> mock(PluginFunctionNamesProjection.class))
        .withBean(PluginPromptTasks.class, () -> mock(PluginPromptTasks.class))
        .withBean(PluginPromptResources.class, () -> mock(PluginPromptResources.class))
        .run(
            context -> {
              Throwable failure = context.getStartupFailure();
              assertNotNull(failure);
              var missing =
                  assertInstanceOf(
                      NoSuchBeanDefinitionException.class,
                      NestedExceptionUtils.getMostSpecificCause(failure));
              assertEquals(PluginResourceGateway.class, missing.getBeanType());
            });
  }

  private static final String PLUGIN_ID = "wiring-plugin";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");

  /** 组合根只装配一个运行期所有者；Canvas 目录来源与空闲回收器都绑在它上面，context 关闭即收敛。 */
  @Test
  void wiresOneRuntimeOwnedCatalogAndConvergesOnShutdown() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      CredentialFixture credentials = credentialFixture();
      registerHost(context, credentials);
      WiringPlugin plugin = new WiringPlugin();
      context.registerBean("wiringPlugin", Plugin.class, () -> plugin);
      context.refresh();

      PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
      PluginCanvasFunctionCatalogSource source =
          context.getBean(PluginCanvasFunctionCatalogSource.class);
      PluginCatalogIdleReaper reaper = context.getBean(PluginCatalogIdleReaper.class);
      assertEquals(1, context.getBeansOfType(PluginCatalogRuntime.class).size());
      assertEquals(1, context.getBeansOfType(PluginCanvasFunctionCatalogSource.class).size());
      assertEquals(1, context.getBeansOfType(PluginCatalogIdleReaper.class).size());
      assertTrue(context.getBeansOfType(PluginCatalogSnapshot.class).isEmpty());
      assertTrue(context.getBeansOfType(HarnessCatalog.class).isEmpty());
      assertTrue(context.getBeansOfType(CanvasFunctionCatalog.class).isEmpty());
      assertTrue(reaper.isRunning(), "the idle reaper must be started with the context");

      try (PluginCanvasFunctionCatalogSource.Lease lease = source.acquire(OWNER_USER_ID)) {
        assertTrue(lease.catalog().list().isEmpty());
        context.close();
        assertEquals(0, plugin.closes.get(), "shutdown must not kill a leased instance");
        assertTrue(lease.catalog().list().isEmpty(), "the active lease survives context shutdown");
      }
      assertEquals(1, plugin.closes.get(), "the last lease must release the instance");
      verify(credentials.store()).scope(eq(OWNER_USER_ID), eq(plugin), any(PluginConfig.class));
      verifyNoMoreInteractions(credentials.store());
      verifyNoInteractions(credentials.access());

      assertFalse(reaper.isRunning(), "closing the context must stop the idle reaper");
      assertThrows(IllegalStateException.class, runtime::acquire);
      assertThrows(
          IllegalStateException.class,
          () -> source.acquire(OWNER_USER_ID, null),
          "the production canvas source must be bound to the closed runtime, not to a static"
              + " catalog");
    }
  }

  /** 可选 JAR 只通过运行时 classpath 接入：真实 configure 冻结贡献，启动不解析凭据或发送请求。 */
  @Test
  void realMavisIsInstalledAndFrozenWithoutResolvingCredentials() {
    AtomicInteger requests = new AtomicInteger();
    CredentialFixture credentials = credentialFixture();
    RuntimeMavisTestSupport.withMavis(
            new ApplicationContextRunner()
                .withUserConfiguration(
                    PluginCatalogConfiguration.class, RegistryConfiguration.class)
                // PluginCatalogRuntime 显式依赖 systemProxySelector：隔离组合根提供直连的合法 selector
                // 依赖，不安装 JVM 全局代理，保持与其他用例的全局代理隔离。
                .withBean(
                    "systemProxySelector",
                    ProxySelector.class,
                    () -> HttpProxySelector.fixed(null, ""))
                .withBean(
                    PluginContextFactory.class,
                    () ->
                        new PluginContextFactory(
                            credentials.store(),
                            mock(PluginResourceGateway.class),
                            () -> mock(PluginPromptTasks.class),
                            mock(PluginPromptResources.class)))
                .withBean(
                    PluginConfigurationRepository.class,
                    () -> PluginConfigurationFakes.repository("minimax-mavis")),
            requests)
        .run(
            context -> {
              assertTrue(context.getStartupFailure() == null);
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginCanvasFunctionCatalogSource source =
                  context.getBean(PluginCanvasFunctionCatalogSource.class);
              assertTrue(context.getBean(PluginCatalogIdleReaper.class).isRunning());

              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertEquals(1, lease.snapshot().configuredPlugins().size());
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog().list().isEmpty());
              }
              try (PluginCanvasFunctionCatalogSource.Lease lease = source.acquire(OWNER_USER_ID)) {
                assertTrue(lease.catalog().list().isEmpty());
              }
              assertEquals(0, requests.get());
              verify(credentials.store(), atLeastOnce())
                  .scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class));
              verifyNoMoreInteractions(credentials.store());
              verifyNoInteractions(credentials.access());
            });
  }

  private static CredentialFixture credentialFixture() {
    PluginCredentialStore store = mock(PluginCredentialStore.class);
    PluginCredentialAccess access = mock(PluginCredentialAccess.class);
    when(store.scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class)))
        .thenReturn(access);
    return new CredentialFixture(store, access);
  }

  private static void registerHost(AnnotationConfigApplicationContext context) {
    registerHost(context, credentialFixture());
  }

  private static void registerHost(
      AnnotationConfigApplicationContext context, CredentialFixture credentials) {
    context.addBeanFactoryPostProcessor(new PropertySourcesPlaceholderConfigurer());
    context.register(PluginCatalogConfiguration.class, RegistryConfiguration.class);
    // PluginCatalogRuntime 显式依赖 systemProxySelector：隔离组合根提供直连的合法 selector 依赖，
    // 不安装 JVM 全局代理，保持与其他用例的全局代理隔离。
    context.registerBean(
        "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""));
    context.registerBean(
        PluginContextFactory.class,
        () ->
            new PluginContextFactory(
                credentials.store(),
                mock(PluginResourceGateway.class),
                () -> mock(PluginPromptTasks.class),
                mock(PluginPromptResources.class)));
    context.registerBean(
        PluginConfigurationRepository.class, () -> PluginConfigurationFakes.repository(PLUGIN_ID));
  }

  private record CredentialFixture(PluginCredentialStore store, PluginCredentialAccess access) {}

  @Configuration(proxyBeanMethods = false)
  static class RegistryConfiguration {

    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }

  /** 无普通配置、无秘密、不贡献任何能力的最小安装定义。 */
  private static final class WiringPlugin implements Plugin {

    private final AtomicInteger closes = new AtomicInteger();

    private final PluginDescriptor descriptor =
        new PluginDescriptor(PLUGIN_ID, "Wiring Plugin", "1.0");

    private final PluginConfigSchema schema =
        new PluginConfigSchema(
            new InputSchema("config", Map.of(), Set.of(), false), "{}", Map.of());

    @Override
    public PluginDescriptor descriptor() {
      return descriptor;
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return schema;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return new PluginInstance() {
        @Override
        public <T> List<T> contributions(Class<T> type) {
          return List.of();
        }

        @Override
        public void close() {
          closes.incrementAndGet();
        }
      };
    }
  }
}
