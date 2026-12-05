package fun.fengwk.kkstudio.platform.settings;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.platform.harness.model.PolicyHttpRequestSender;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;

import java.net.ProxySelector;

/** Shared, address-pinned HTTP transport for Provider and plugin requests. */
@Configuration(proxyBeanMethods = false)
@Import(OutboundDestinationResolver.class)
public class OutboundHttpConfiguration {

  @Bean(name = "modelExecutionRequestSender", destroyMethod = "close")
  @ConditionalOnMissingBean(name = "modelExecutionRequestSender")
  public PolicyHttpRequestSender modelExecutionRequestSender(
      @Qualifier("systemProxySelector") ProxySelector proxySelector,
      OutboundDestinationResolver destinationResolver) {
    return new PolicyHttpRequestSender(proxySelector, destinationResolver);
  }

  @Bean
  public PluginHttpClient pluginHttpClient(
      @Qualifier("modelExecutionRequestSender") PolicyHttpRequestSender sender) {
    return sender.pluginClient();
  }
}
