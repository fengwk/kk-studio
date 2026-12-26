package fun.fengwk.kkstudio.platform.cluster;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.UUID;

/**
 * 与 IDE 路由无关的公共集群装配。
 *
 * <p>{@code cluster_node} 租约既服务于 IDE 单跳路由，也服务于 realtime 跨节点发布判定。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ClusterProperties.class)
public class ClusterPresenceConfiguration {

  /** 实时跨节点发布所需的轻量节点存在快照；与 IDE 路由共享同一 {@code cluster_node} 租约事实。 */
  @Bean
  public ClusterNodePresence clusterNodePresence(
      JdbcClient jdbcClient, @Qualifier("nodeInstanceId") UUID nodeInstanceId) {
    return new ClusterNodePresence(jdbcClient, nodeInstanceId);
  }
}
