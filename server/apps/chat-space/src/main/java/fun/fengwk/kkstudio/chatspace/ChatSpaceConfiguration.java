package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;

@Configuration(proxyBeanMethods = false)
@ComponentScan(basePackageClasses = ChatSpaceConfiguration.class)
public class ChatSpaceConfiguration {
  @Bean
  SpaceAccess spaceAccess(
      SpaceRelations relations,
      StudioUserLock users,
      JdbcClient jdbc,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents) {
    return new SpaceAccess(relations, users, jdbc, environments, agents);
  }
}
