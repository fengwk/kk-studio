package fun.fengwk.kkstudio.platform.cluster;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.harness.realtime.RealtimeSubscriptionService;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;

/** 通用集群注册、认证、内部 HTTP 与本节点生命周期装配。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ClusterProperties.class)
public class ClusterConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public JdbcClusterNodeRegistry clusterNodeRegistry(
      JdbcClient jdbcClient,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      ClusterProperties clusterProperties) {
    return new JdbcClusterNodeRegistry(jdbcClient, nodeInstanceId, clusterProperties);
  }

  /** 跨节点内部 HTTP 唯一共享客户端；所有调用都必须自行施加有界响应与总超时。 */
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(name = "clusterInternalHttpClient")
  public HttpClient clusterInternalHttpClient(
      ClusterProperties properties, ObjectProvider<SslBundles> sslBundles) {
    HttpClient.Builder builder =
        HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER);
    String bundleName = properties.getSslBundle();
    if (bundleName != null && !bundleName.isBlank()) {
      builder.sslContext(sslBundles.getObject().getBundle(bundleName).createSslContext());
    }
    return builder.build();
  }

  @Bean
  @ConditionalOnMissingBean
  public ClusterInternalAuthentication clusterInternalAuthentication(
      ClusterProperties clusterProperties,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      Clock clock) {
    return new HmacClusterInternalAuthentication(clusterProperties, nodeInstanceId, clock);
  }

  @Bean
  public ClusterNodeLifecycle clusterNodeLifecycle(
      JdbcClusterNodeRegistry clusterNodeRegistry,
      ClusterProperties clusterProperties,
      RealtimeSubscriptionService realtimeSubscriptions) {
    return new ClusterNodeLifecycle(clusterNodeRegistry, clusterProperties, realtimeSubscriptions);
  }
}
