package fun.fengwk.kkstudio.ide.browser;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.ide.cluster.IdeBrowserUseClient;
import fun.fengwk.kkstudio.platform.cluster.ClusterNodeRegistry;
import fun.fengwk.kkstudio.platform.cluster.NodeRpc;

import java.util.UUID;

/** Configures the browser IDE-use registry and its remote node-RPC client. */
@Configuration(proxyBeanMethods = false)
public class IdeBrowserUseConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public IdeBrowserUseRegistry ideBrowserUseRegistry(
      IdeConnectionEndedPublisher connectionEndedPublisher) {
    return new IdeBrowserUseRegistry(connectionEndedPublisher);
  }

  @Bean
  @ConditionalOnMissingBean
  public IdeBrowserUseClient ideBrowserUseClient(
      NodeRpc rpc,
      ClusterNodeRegistry nodeRegistry,
      IdeBrowserUseRegistry registry,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId) {
    return new IdeBrowserUseClient(rpc, nodeRegistry, registry, nodeInstanceId);
  }
}
