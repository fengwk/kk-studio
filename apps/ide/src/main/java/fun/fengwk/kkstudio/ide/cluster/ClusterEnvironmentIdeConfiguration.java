package fun.fengwk.kkstudio.ide.cluster;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.cluster.ClusterInternalAuthentication;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;

import java.net.http.HttpClient;

/** IDE owner 路由与有界 metadata client 的装配。 */
@Configuration(proxyBeanMethods = false)
public class ClusterEnvironmentIdeConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public IdeClusterClient ideClusterClient(
      @Qualifier("clusterInternalHttpClient") HttpClient httpClient,
      ClusterInternalAuthentication authentication,
      ClusterProperties properties,
      ObjectMapper objectMapper) {
    return new IdeClusterClient(
        httpClient,
        objectMapper,
        authentication,
        IdeClusterClient.DEFAULT_REQUEST_TIMEOUT,
        properties.getMaxMetadataResponseBytes());
  }

  @Bean
  public IdeOwnerRouter ideOwnerRouter(
      ClusterNodeRegistry registry, IdeClusterClient client, IdeViewService ideViewService) {
    return new IdeOwnerRouter(registry, client, ideViewService);
  }
}
