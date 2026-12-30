package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.chatspace.ExecutionDiscoveryArgs.Action;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations.Operation;

import java.util.List;

@Configuration(proxyBeanMethods = false)
class ExecutionDiscoveryOperations {
  @Bean
  Operation executionSpaceShow(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.show", false, Action.SHOW, discovery);
  }

  @Bean
  Operation executionSpaceList(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.list", false, Action.LIST, discovery);
  }

  @Bean
  Operation executionSpaceInfo(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.info", false, Action.INFO, discovery);
  }

  @Bean
  Operation executionSpaceFind(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("space.find", false, Action.FIND, discovery);
  }

  @Bean
  Operation executionUserInfo(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("user.info", true, Action.INFO, discovery);
  }

  @Bean
  Operation executionUserList(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("user.list", true, Action.LIST, discovery);
  }

  @Bean
  Operation executionUserInspect(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("user.inspect", true, Action.INSPECT, discovery);
  }

  @Bean
  Operation executionUserFind(ExecutionDiscovery discovery) {
    return new DiscoveryOperation("user.find", true, Action.FIND, discovery);
  }

  private record DiscoveryOperation(
      String name, boolean personal, Action action, ExecutionDiscovery discovery)
      implements Operation {
    @Override
    public ExecutionResult execute(Execution execution, List<String> args) {
      return discovery.execute(execution, personal, action, args);
    }
  }
}
