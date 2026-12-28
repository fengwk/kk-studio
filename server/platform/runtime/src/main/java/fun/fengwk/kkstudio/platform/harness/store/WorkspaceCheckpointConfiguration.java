package fun.fengwk.kkstudio.platform.harness.store;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class WorkspaceCheckpointConfiguration {

  @Bean
  public PostgresqlDriverStorageFactory workspaceCheckpointStorageFactory() {
    return WorkspaceCheckpoints.storageFactory();
  }
}
