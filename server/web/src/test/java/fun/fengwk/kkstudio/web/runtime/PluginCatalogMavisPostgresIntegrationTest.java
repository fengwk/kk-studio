package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.settings.HttpProxySelector;
import fun.fengwk.kkstudio.web.WebPostgresTestSupport;

import javax.sql.DataSource;

import java.net.ProxySelector;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 真实 Mavis 发行物、真实组合根与隔离 PostgreSQL 上的插件目录回归。
 *
 * <p>覆盖按用户首次租用使用默认配置且不创建配置行、运行中节点按持久值应用新修订，以及重启后恢复持久值。Mavis 的传输被替换为禁止出网的替身， 启动与重启都不读凭据、不发远端请求。
 */
class PluginCatalogMavisPostgresIntegrationTest {

  private static final String MAVIS = "minimax-mavis";
  private static final UUID OWNER_USER_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final String ENABLED_DEFAULTS = "{\"enabled\":true}";
  private static final String DISABLED_VALUES = "{\"enabled\":false}";
  private static final int ENABLED_TOOL_COUNT = 15;

  private final AtomicInteger remoteRequests = new AtomicInteger();
  private final PluginCredentialStore credentialStore = mock(PluginCredentialStore.class);
  private final PluginCredentialAccess credentialAccess = mock(PluginCredentialAccess.class);
  private DataSource dataSource;

  @BeforeEach
  void createIsolatedDatabase() {
    when(credentialStore.scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class)))
        .thenReturn(credentialAccess);
    dataSource = WebPostgresTestSupport.createIsolatedDatabase();
  }

  /** 两个节点首次租用均使用 revision 1 默认值，不写入用户配置行。 */
  @Test
  void concurrentFirstOwnerReadsUseDefaultsWithoutCreatingRows() throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> toolCounts = new ArrayList<>();
      for (int index = 0; index < 2; index++) {
        toolCounts.add(
            executor.submit(
                () -> {
                  start.await();
                  int[] count = new int[1];
                  contextRunner()
                      .run(context -> count[0] = toolCount(runtime(context), OWNER_USER_ID));
                  return count[0];
                }));
      }
      start.countDown();
      assertEquals(ENABLED_TOOL_COUNT, toolCounts.get(0).get(30, TimeUnit.SECONDS));
      assertEquals(ENABLED_TOOL_COUNT, toolCounts.get(1).get(30, TimeUnit.SECONDS));
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
    }
    assertEquals(List.of(), storedRows());
    assertEquals(0, remoteRequests.get());
    verifyCredentialScopeAndNoAccess();
  }

  /** 保存停用修订后运行中节点回读应用；全新上下文按持久值恢复，schema 默认值仍是启用。 */
  @Test
  void runningAndRestartedNodesApplyThePersistedRevision() {
    contextRunner()
        .run(
            running -> {
              PluginCatalogRuntime runtime = runtime(running);
              assertEquals(ENABLED_TOOL_COUNT, toolCount(runtime, OWNER_USER_ID));

              PluginConfigurationRepository repository =
                  new PluginConfigurationRepository(JdbcClient.create(dataSource));
              new TransactionTemplate(new DataSourceTransactionManager(dataSource))
                  .executeWithoutResult(
                      status -> {
                        repository.insertIfMissing(OWNER_USER_ID, MAVIS, ENABLED_DEFAULTS);
                        assertTrue(repository.update(OWNER_USER_ID, MAVIS, 1L, DISABLED_VALUES));
                      });
              assertEquals(
                  0, toolCount(runtime, OWNER_USER_ID), "disabled Mavis must contribute no tool");
            });
    assertEquals(List.of("2:{\"enabled\": false}"), storedRows());

    contextRunner()
        .run(
            restarted -> {
              assertEquals(0, toolCount(runtime(restarted), OWNER_USER_ID));
              assertEquals(
                  ENABLED_DEFAULTS,
                  restarted
                      .getBean(PluginRegistry.class)
                      .find(MAVIS)
                      .orElseThrow()
                      .configurationSchema()
                      .defaultsJson());
            });
    assertEquals(
        List.of("2:{\"enabled\": false}"), storedRows(), "restart must not rewrite values");
    assertEquals(0, remoteRequests.get());
    verifyCredentialScopeAndNoAccess();
  }

  private void verifyCredentialScopeAndNoAccess() {
    verify(credentialStore, atLeastOnce())
        .scope(any(UUID.class), any(Plugin.class), any(PluginConfig.class));
    verifyNoMoreInteractions(credentialStore);
    verifyNoInteractions(credentialAccess);
  }

  private ApplicationContextRunner contextRunner() {
    return RuntimeMavisTestSupport.withMavis(
        new ApplicationContextRunner()
            .withUserConfiguration(PluginCatalogConfiguration.class, RegistryConfiguration.class)
            .withBean(
                PluginContextFactory.class,
                () ->
                    new PluginContextFactory(
                        credentialStore,
                        mock(PluginResourceGateway.class),
                        () -> mock(PluginPromptTasks.class),
                        mock(PluginPromptResources.class)))
            // 隔离组合根提供直连的 selector 依赖，不安装 JVM 全局代理。
            .withBean(
                "systemProxySelector", ProxySelector.class, () -> HttpProxySelector.fixed(null, ""))
            .withBean(
                PluginConfigurationRepository.class,
                () -> new PluginConfigurationRepository(JdbcClient.create(dataSource))),
        remoteRequests);
  }

  private static PluginCatalogRuntime runtime(ApplicationContext context) {
    return context.getBean(PluginCatalogRuntime.class);
  }

  private static int toolCount(PluginCatalogRuntime runtime, UUID ownerUserId) {
    try (PluginCatalogRuntime.Lease lease = runtime.acquire(ownerUserId)) {
      return lease.snapshot().pluginTools(MAVIS).size();
    }
  }

  private List<String> storedRows() {
    return JdbcClient.create(dataSource)
        .sql(
            "select version || ':' || config from plugin_configuration"
                + " where owner_user_id = :ownerUserId order by plugin_id")
        .param("ownerUserId", OWNER_USER_ID)
        .query(String.class)
        .list();
  }

  @Configuration(proxyBeanMethods = false)
  static class RegistryConfiguration {

    @Bean
    PluginRegistry pluginRegistry(ObjectProvider<Plugin> plugins) {
      return new PluginRegistry(plugins.orderedStream().toList());
    }
  }
}
