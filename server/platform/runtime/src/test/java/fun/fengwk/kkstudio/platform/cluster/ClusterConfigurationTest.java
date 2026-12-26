package fun.fengwk.kkstudio.platform.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeConfiguration;
import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;

import java.net.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 通用集群 Bean 在不扫描 IDE 模块时仍可装配。 */
class ClusterConfigurationTest {

  @Test
  void genericClusterBeansAreAvailableWithoutIdeContext() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      context.registerBean(JdbcClient.class, () -> mock(JdbcClient.class));
      context.registerBean(
          PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
      context.registerBean(Clock.class, Clock::systemUTC);
      context.registerBean("nodeInstanceId", UUID.class, UUID::randomUUID);
      context.registerBean(SslBundles.class, DefaultSslBundleRegistry::new);
      context.register(ClusterConfiguration.class, RealtimeConfiguration.class);
      context.refresh();

      assertNotNull(context.getBean(ClusterNodeRegistry.class));
      assertNotNull(context.getBean(ClusterInternalAuthentication.class));
      HttpClient client = context.getBean("clusterInternalHttpClient", HttpClient.class);
      // Without an explicit selector, node traffic would inherit the JVM default proxy.
      assertEquals(
          List.of(Proxy.NO_PROXY),
          client.proxy().orElseThrow().select(URI.create("https://cluster-node.example")));
      assertNotNull(context.getBean(ClusterNodeLifecycle.class));
      assertNotNull(context.getBean(RealtimeSubscriptionService.class));
    }
  }

  /** 未知 SSL bundle 必须继续使共享内部 HTTP 客户端启动失败。 */
  @Test
  void unknownSslBundleFailsStartup() {
    try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
      context
          .getEnvironment()
          .getPropertySources()
          .addFirst(
              new MapPropertySource(
                  "test", Map.of("kk-studio.cluster.ssl-bundle", "missing-cluster-bundle")));
      context.registerBean(JdbcClient.class, () -> mock(JdbcClient.class));
      context.registerBean(
          PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
      context.registerBean(Clock.class, Clock::systemUTC);
      context.registerBean("nodeInstanceId", UUID.class, UUID::randomUUID);
      context.registerBean(SslBundles.class, DefaultSslBundleRegistry::new);
      context.registerBean(
          RealtimeSubscriptionService.class, () -> mock(RealtimeSubscriptionService.class));
      context.register(ClusterConfiguration.class);

      BeanCreationException failure = assertThrows(BeanCreationException.class, context::refresh);
      NoSuchSslBundleException cause =
          assertInstanceOf(NoSuchSslBundleException.class, failure.getMostSpecificCause());
      assertTrue(cause.getMessage().contains("missing-cluster-bundle"));
    }
  }
}
