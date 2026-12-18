package fun.fengwk.kkstudio.web;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.chatspace.ChatSpaceConfiguration;
import fun.fengwk.kkstudio.ide.gateway.IdeGatewayFilter;
import fun.fengwk.kkstudio.platform.environment.cluster.EnvironmentClusterConfiguration;
import fun.fengwk.kkstudio.platform.orchestration.relay.DaemonRelayConfiguration;

/**
 * @author fengwk
 */
@SpringBootApplication
@Import({
  ChatSpaceConfiguration.class,
  EnvironmentClusterConfiguration.class,
  DaemonRelayConfiguration.class
})
public class WebApplication {

  @Bean
  FilterRegistrationBean<IdeGatewayFilter> ideGatewayRegistration(IdeGatewayFilter filter) {
    var registration = new FilterRegistrationBean<>(filter);
    registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ERROR);
    registration.setOrder(IdeGatewayFilter.ORDER);
    return registration;
  }

  public static void main(String[] args) {
    SpringApplication.run(WebApplication.class, args);
  }
}
