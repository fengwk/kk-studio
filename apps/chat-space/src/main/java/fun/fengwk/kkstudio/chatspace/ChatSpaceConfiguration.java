package fun.fengwk.kkstudio.chatspace;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceAccess;
import fun.fengwk.kkstudio.platform.orchestration.ChatSpaceRelations;

@Configuration(proxyBeanMethods = false)
@ComponentScan(basePackageClasses = ChatSpaceConfiguration.class)
public class ChatSpaceConfiguration {
  @Bean
  ChatSpaceAccess chatSpaceAccess(
      ChatSpaceRelations relations,
      StudioUserLock users,
      JdbcClient jdbc,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents) {
    return new ChatSpaceAccess(relations, users, jdbc, environments, agents);
  }
}
