package fun.fengwk.kkstudio.platform.environment;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.platform.cluster.ClusterProperties;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentOwnerRoutes;

import java.time.Clock;
import java.util.UUID;

/** 由 Platform 组件扫描装配的 Environment 时钟、节点身份、owner 路由与 Daemon 发布版本。 */
@Configuration(proxyBeanMethods = false)
public class EnvironmentConfiguration {

  @Bean
  @ConditionalOnMissingBean
  public Clock environmentClock() {
    return Clock.systemUTC();
  }

  @Bean(name = "nodeInstanceId")
  @ConditionalOnMissingBean(name = "nodeInstanceId")
  public UUID nodeInstanceId() {
    return UUID.randomUUID();
  }

  /** 按 Environment 当前连接行 owner/lease 快照解析 READY 与 runtime owner 路由。 */
  @Bean
  @ConditionalOnMissingBean
  public EnvironmentOwnerRoutes environmentOwnerRoutes(
      JdbcClient jdbcClient,
      @Qualifier("nodeInstanceId") UUID nodeInstanceId,
      ClusterProperties clusterProperties) {
    return new EnvironmentOwnerRoutes(jdbcClient, nodeInstanceId, clusterProperties);
  }

  /** 安装脚本固定到运行中 Platform 的构建版本；显式配置只用于打包外的定向测试，生产保持空值并读取 JAR manifest。 */
  @Bean(name = "daemonReleaseVersion")
  @ConditionalOnMissingBean(name = "daemonReleaseVersion")
  public String daemonReleaseVersion(
      @Value("${kk-studio.daemon.release-version:}") String configuredVersion) {
    return configuredVersion == null || configuredVersion.isBlank()
        ? PlatformBuildInfo.version()
        : configuredVersion.strip();
  }
}
