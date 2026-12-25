package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionDefinition;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalog;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.sql.DataSource;

import java.net.ProxySelector;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 真实隔离 PostgreSQL 上 Media 插件的归属与启停往返。
 *
 * <p>Media 是 {@code image.crop} 的唯一 owner：用户租用时使用启用的默认配置而不创建配置行；停用后目录不再提供该函数且不回退到内置
 * adapter，重新启用后由同一 owner 恢复。 Media 不声明秘密，从不读写凭据。
 */
class MediaPluginPostgresIntegrationTest {

  private static final String PLUGIN_ID = "media";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final String IMAGE_CROP_FUNCTION = "image.crop";
  private static final String PLUGIN_PACKAGE_PREFIX = "fun.fengwk.kkstudio.plugin.";
  private static final String MEDIA_AUTO_CONFIGURATION =
      PLUGIN_PACKAGE_PREFIX + "media.MediaAutoConfiguration";
  private static final String MEDIA_FUNCTION_ADAPTER =
      PLUGIN_PACKAGE_PREFIX + "media.MediaFunctionAdapter";

  private DataSource dataSource;
  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private PluginAuthAttemptRepository authAttemptRepository;

  @BeforeEach
  void setUp() {
    dataSource = WebPostgresTestSupport.createIsolatedDatabase();
    JdbcClient jdbcClient = JdbcClient.create(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbcClient);
    credentialRepository = new PluginCredentialRepository(jdbcClient);
    authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
  }

  /** 用户默认配置启用 image.crop：目录只有 owner 贡献的函数，没有内置 adapter 兜底。 */
  @Test
  void defaultsEnableTheMediaOwnerWithoutPersistingRows() {
    createContextRunner()
        .run(
            context -> {
              PluginRegistry registry = context.getBean(PluginRegistry.class);
              assertEquals(
                  List.of(PLUGIN_ID),
                  registry.plugins().stream()
                      .map(plugin -> plugin.descriptor().pluginId())
                      .toList(),
                  "media must be the only installed Plugin");
              assertTrue(
                  context.getBeansOfType(CanvasFunctionAdapter.class).isEmpty(),
                  "media must not also publish a builtin adapter bean");

              try (PluginCatalogRuntime.Lease lease =
                  context.getBean(PluginCatalogRuntime.class).acquire(OWNER_USER_ID)) {
                PluginCatalogSnapshot snapshot = lease.snapshot();
                assertEquals(
                    1L,
                    snapshot.configuredPlugins().stream()
                        .collect(
                            Collectors.toMap(
                                configured -> configured.descriptor().pluginId(),
                                configured -> configured.config().revision()))
                        .get(PLUGIN_ID));
                assertEquals(List.of(IMAGE_CROP_FUNCTION), functionNames(snapshot));
                CanvasFunctionCatalog.RegisteredFunction registered =
                    PluginCanvasFunctionCatalog.of(snapshot)
                        .catalog()
                        .find(IMAGE_CROP_FUNCTION)
                        .orElseThrow();
                assertTrue(registered.enabled(), "default configuration enables image.crop");
                assertNull(registered.unavailableReason());
                assertEquals(MEDIA_FUNCTION_ADAPTER, registered.adapter().getClass().getName());
                PluginCatalogSnapshot.ConfiguredPlugin owner = snapshot.configuredPlugins().get(0);
                assertEquals(
                    List.of(IMAGE_CROP_FUNCTION),
                    PluginCanvasFunctionCatalog.of(snapshot)
                        .functionNames(owner.descriptor().pluginId()));
              }
              assertTrue(configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
              assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
            });
  }

  /** 停用后目录不再提供 image.crop，重新启用后由同一 owner 恢复。 */
  @Test
  void disablingAndReenablingRoundTripsTheOwnedFunction() {
    createContextRunner()
        .run(
            context -> {
              PluginCatalogRuntime runtime = context.getBean(PluginCatalogRuntime.class);
              PluginConfigurationService configuration = configurationService(context);

              configuration.configure(
                  OWNER_USER_ID, PLUGIN_ID, 1L, "{\"enabled\":false}", Map.of(), false);
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot()).catalog().list().isEmpty());
                assertTrue(
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .functionNames(PLUGIN_ID)
                        .isEmpty());
              }
              assertTrue(context.getBeansOfType(CanvasFunctionAdapter.class).isEmpty());

              configuration.configure(
                  OWNER_USER_ID, PLUGIN_ID, 2L, "{\"enabled\":true}", Map.of(), false);
              try (PluginCatalogRuntime.Lease lease = runtime.acquire(OWNER_USER_ID)) {
                CanvasFunctionCatalog.RegisteredFunction registered =
                    PluginCanvasFunctionCatalog.of(lease.snapshot())
                        .catalog()
                        .find(IMAGE_CROP_FUNCTION)
                        .orElseThrow();
                assertTrue(registered.enabled());
                assertEquals(MEDIA_FUNCTION_ADAPTER, registered.adapter().getClass().getName());
              }
              assertEquals(
                  3L,
                  configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow().version());
            });
  }

  private static List<String> functionNames(PluginCatalogSnapshot snapshot) {
    return PluginCanvasFunctionCatalog.of(snapshot).catalog().list().stream()
        .map(CanvasFunctionCatalog.RegisteredFunction::function)
        .map(CanvasFunctionDefinition::name)
        .toList();
  }

  /** 隔离组合根：真实 PostgreSQL 仓储，runtime-only 插件经反射装配为容器里的安装定义。 */
  private ApplicationContextRunner createContextRunner() {
    Class<?> mediaAutoConfiguration;
    try {
      mediaAutoConfiguration = Class.forName(MEDIA_AUTO_CONFIGURATION);
    } catch (ClassNotFoundException error) {
      throw new AssertionError(
          "MediaAutoConfiguration must be available on the test runtime classpath", error);
    }
    DatabasePluginCredentialStore credentialStore =
        new DatabasePluginCredentialStore(credentialRepository, Clock.systemUTC());
    return new ApplicationContextRunner()
        .withUserConfiguration(PluginCatalogConfiguration.class, RegistryConfiguration.class)
        .withConfiguration(AutoConfigurations.of(mediaAutoConfiguration))
        // 隔离组合根提供直连的 selector 依赖，不安装 JVM 全局代理。
        .withBean(
            "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""))
        .withBean(
            PluginContextFactory.class,
            () ->
                new PluginContextFactory(
                    credentialStore,
                    mock(PluginResourceGateway.class),
                    () -> mock(PluginPromptTasks.class),
                    mock(PluginPromptResources.class)))
        .withBean(PluginConfigurationRepository.class, () -> configurationRepository);
  }

  /** 与生产一致的用户归属写入口。 */
  private PluginConfigurationService configurationService(ApplicationContext context) {
    PluginRegistry registry = context.getBean(PluginRegistry.class);
    return new PluginConfigurationService(
        registry,
        configurationRepository,
        credentialRepository,
        authAttemptRepository,
        context.getBean(PluginContextFactory.class),
        new PluginAgentDependencies(registry, configurationRepository, mock(AgentRepository.class)),
        new DataSourceTransactionManager(dataSource),
        mock(NotificationBus.class));
  }

  @Configuration(proxyBeanMethods = false)
  static class RegistryConfiguration {
    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }
}
