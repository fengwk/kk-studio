package fun.fengwk.kkstudio.ide.cluster;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.ide.view.IdeViewService;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

/** IDE owner routing and metadata RPC client configuration. */
@Configuration(proxyBeanMethods = false)
public class ClusterEnvironmentIdeConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public IdeClusterClient ideClusterClient(NodeRpc rpc) {
    return new IdeClusterClient(rpc);
  }

  @Bean
  public IdeOwnerRouter ideOwnerRouter(
      EnvironmentOwnerRoutes registry, IdeClusterClient client, IdeViewService ideViewService) {
    return new IdeOwnerRouter(registry, client, ideViewService);
  }
}
