package fun.fengwk.kkstudio.platform.harness.realtime;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;

import java.util.UUID;

/** Realtime 集群订阅租约装配。 */
@Configuration(proxyBeanMethods = false)
public class RealtimeConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public RealtimeSubscriptionService realtimeSubscriptionService(
      JdbcClient jdbcClient,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      ClusterProperties clusterProperties) {
    return new RealtimeSubscriptionService(jdbcClient, nodeInstanceId, clusterProperties);
  }
}
