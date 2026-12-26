package fun.fengwk.kkstudio.ide.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;

import io.micrometer.context.ContextSnapshotFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.ide.EnvironmentIdeConfiguration;
import fun.fengwk.kkstudio.ide.browser.IdeBrowserUseAccess;
import fun.fengwk.kkstudio.ide.view.IdeDataGrantService;
import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.cluster.ClusterConfiguration;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeLifecycle;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodePresence;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterPresenceConfiguration;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.daemon.server.EnvironmentDaemonServer;
import fun.fengwk.kkstudio.platform.environment.EnvironmentConfiguration;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeConfiguration;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;
import fun.fengwk.kkstudio.platform.orchestration.SessionBlobAccess;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;

import javax.sql.DataSource;

import java.time.Clock;

/** IDE 路由与独立平台 cluster 配置组合后按显式类型装配，不使用 Primary 服务别名。 */
class ClusterEnvironmentIdeConfigurationTest {

  @Test
  void combinedConfigurationWiresOwnerRouterAndViewServiceByType() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      context.registerBean(JdbcClient.class, () -> mock(JdbcClient.class));
      context.registerBean(
          PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
      context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(mock(DataSource.class)));
      context.registerBean(
          EnvironmentDaemonServer.class, () -> mock(EnvironmentDaemonServer.class));
      context.registerBean(NotificationBus.class, () -> mock(NotificationBus.class));
      context.registerBean(SpaceAccess.class, () -> mock(SpaceAccess.class));
      context.registerBean(SessionBlobRefManager.class, () -> mock(SessionBlobRefManager.class));
      context.registerBean(StorageBlobRepository.class, () -> mock(StorageBlobRepository.class));
      context.registerBean(
          StorageBlobContentService.class, () -> mock(StorageBlobContentService.class));
      context.registerBean(IdeBrowserUseAccess.class, () -> mock(IdeBrowserUseAccess.class));
      context.registerBean(StudioAccountService.class, () -> mock(StudioAccountService.class));
      context.registerBean(IdeDataGrantService.class, () -> mock(IdeDataGrantService.class));
      context.registerBean(Clock.class, Clock::systemUTC);
      context.registerBean(NodeRpc.class, () -> mock(NodeRpc.class));
      context.registerBean(SslBundles.class, DefaultSslBundleRegistry::new);
      context.registerBean(ObjectMapper.class, () -> JsonMapper.builder().build());
      context.registerBean(
          ContextSnapshotFactory.class,
          () -> ContextSnapshotFactory.builder().clearMissing(true).build());
      context.register(
          SessionBlobAccess.class,
          EnvironmentIdeConfiguration.class,
          ClusterEnvironmentIdeConfiguration.class,
          ClusterConfiguration.class,
          ClusterPresenceConfiguration.class,
          EnvironmentConfiguration.class,
          RealtimeConfiguration.class);
      context.refresh();

      assertInstanceOf(IdeOwnerRouter.class, context.getBean(IdeOwnerRouter.class));
      assertInstanceOf(IdeViewService.class, context.getBean(IdeViewService.class));
      assertNotNull(context.getBean(ClusterNodeRegistry.class));
      assertNotNull(context.getBean(EnvironmentOwnerRoutes.class));
      assertNotNull(context.getBean(ClusterInternalAuthentication.class));
      assertNotNull(context.getBean(ClusterNodePresence.class));
      assertNotNull(context.getBean(ClusterNodeLifecycle.class));
      assertNotNull(context.getBean(RealtimeSubscriptionService.class));
      assertEquals(1, context.getBeansOfType(IdeClusterClient.class).size());
    }
  }
}
