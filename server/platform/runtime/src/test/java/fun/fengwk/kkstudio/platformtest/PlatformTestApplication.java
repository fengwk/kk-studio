package fun.fengwk.kkstudio.platformtest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketResponse;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.environment.preparation.EnvironmentHostQueries;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.ThreadOperationGuard;
import fun.fengwk.kkstudio.platform.harness.access.ThreadWorkspaces;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.relay.SkillRelay;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.TempArchiveStager;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;

/**
 * Platform 模块的 Spring Boot 测试入口。
 *
 * <p>Platform 不是 Harness 的组合根：生产 {@code EnvironmentSessionListener} 由 web 模块提供，因此测试上下文通过 {@link
 * PlatformHarnessTestConfiguration} 导入一个不做任何事的实现。
 *
 * <p>提供测试专用 {@code S3Client} mock 假件，使启动期 S3 readiness probe 顺利通过而不进行真实网络调用。
 *
 * <p>Platform 集成测试由测试宿主提供 JSON mapper；HTTP wire 严格性由 Web 负责。
 */
@SpringBootApplication(scanBasePackages = "fun.fengwk.kkstudio.platform")
@Import(PlatformHarnessTestConfiguration.class)
public class PlatformTestApplication {
  @Bean
  IdGenerator idGenerator() {
    return TestIds.generator();
  }

  @Bean
  ThreadOperationGuard threadOperationGuard() {
    return mock(ThreadOperationGuard.class);
  }

  @Bean
  TempArchiveStager tempArchiveStager() {
    return mock(TempArchiveStager.class);
  }

  @Bean
  ExecutionTempPublisher executionTempPublisher() {
    return mock(ExecutionTempPublisher.class);
  }

  @Bean
  Clock clock() {
    return Clock.systemUTC();
  }

  @Bean
  PluginResourceGateway pluginResourceGateway() {
    return mock(PluginResourceGateway.class);
  }

  /** 测试宿主注入的 JSON mapper：禁用字母序（保持声明序）、省略 null、按毫秒时间戳写时间、Long 写为字符串。 */
  @Bean
  @Primary
  public JsonMapper testJsonMapper() {
    SimpleModule longToStringModule = new SimpleModule("LongToStringModule");
    longToStringModule.addSerializer(Long.class, new ToStringSerializer(Long.class));
    longToStringModule.addSerializer(Long.TYPE, new ToStringSerializer(Long.TYPE));
    return JsonMapper.builder()
        .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .changeDefaultPropertyInclusion(
            inclusion -> inclusion.withValueInclusion(JsonInclude.Include.NON_NULL))
        .enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
        .disable(DateTimeFeature.WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS)
        .disable(DateTimeFeature.READ_DATE_TIMESTAMPS_AS_NANOSECONDS)
        .addModule(longToStringModule)
        .build();
  }

  /** Platform 测试保留真实的个人资产授权，不装配 space 共享关系。 */
  @Bean
  SpaceAccess spaceAccess(
      SpaceRelations relations,
      StudioUserLock users,
      JdbcClient jdbc,
      EnvironmentAccessQuery environments,
      AgentAccessQuery agents,
      EnvironmentShareService environmentShares,
      AgentShareService agentShares) {
    return new SpaceAccess(
        relations, users, jdbc, environments, agents, environmentShares, agentShares);
  }

  @Bean
  ThreadWorkspaces threadWorkspaces() {
    return mock(ThreadWorkspaces.class);
  }

  @Bean
  SpaceRelations spaceRelations() {
    return mock(SpaceRelations.class);
  }

  @Bean
  @Primary
  SkillRelay testSkillRelay() {
    return mock(SkillRelay.class);
  }

  /** 宿主准备查询由 Web 组合根按 Environment owner 路由；Platform 测试宿主不连接 Daemon。 */
  @Bean
  EnvironmentHostQueries environmentHostQueries() {
    return mock(EnvironmentHostQueries.class);
  }

  /** 插件执行目录由 Web 组合根装配；Platform 测试宿主不执行插件调用。 */
  @Bean
  PluginCatalogRuntime pluginCatalogRuntime() {
    return mock(PluginCatalogRuntime.class);
  }

  /** 使用真实事务通知发布器，使 settings 写入与通知共用 PostgreSQL 事务。 */
  @Bean
  PostgresNotificationBus testNotificationBus(JdbcTemplate jdbc) {
    return new PostgresNotificationBus(
        jdbc, Set.of(), () -> Duration.ofMillis(100), () -> Duration.ofMillis(100));
  }

  @Bean
  @Primary
  public S3Client testS3Client() {
    S3Client client = mock(S3Client.class);
    when(client.headBucket(any(HeadBucketRequest.class)))
        .thenReturn(HeadBucketResponse.builder().build());
    return client;
  }

  public static void main(String[] args) {
    SpringApplication.run(PlatformTestApplication.class, args);
  }
}
