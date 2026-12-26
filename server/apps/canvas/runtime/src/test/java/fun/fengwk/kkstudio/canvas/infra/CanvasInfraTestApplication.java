package fun.fengwk.kkstudio.canvas.infra;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshotFactory;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.canvas.CanvasUploadOwnership;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionAdapter;
import fun.fengwk.kkstudio.canvas.function.CanvasFunctionCatalog;
import fun.fengwk.kkstudio.canvas.http.CanvasHttpAutoConfiguration;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PluginCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasBlobReleaser;
import fun.fengwk.kkstudio.canvas.testing.TestCanvasFunctionCatalogSource;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.PlatformAutoConfiguration;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.store.HarnessRevocationQuery;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Canvas Infra PostgreSQL 集成测试的最小组合根：只装配 Canvas 运行时，不加载平台、平台适配与 HTTP 边界。
 *
 * <p>同时标注 {@code @TestComponent}，Canvas 运行时的组件扫描（带 {@code TypeExcludeFilter}）因此不会在平台宿主测试里收录它。
 */
@SpringBootConfiguration(proxyBeanMethods = false)
@TestComponent
@Import({StudioUserLock.class, PostCommitDispatcher.class})
@EnableAutoConfiguration(
    exclude = {
      PlatformAutoConfiguration.class,
      CanvasPlatformAutoConfiguration.class,
      CanvasHttpAutoConfiguration.class
    })
public class CanvasInfraTestApplication {

  /** Uses the production publisher for PostgreSQL transaction-aware notification assertions. */
  @Bean
  NotificationBus canvasTestNotificationBus(JdbcTemplate jdbc) {
    return new PostgresNotificationBus(
        jdbc, () -> Duration.ofMillis(100), () -> Duration.ofMillis(100));
  }

  /** 宿主负责成员授权；独立 Canvas 测试只验证领域事务。 */
  @Bean
  SpaceAccess chatSpaceAccess() {
    SpaceAccess access = mock(SpaceAccess.class);
    when(access.visiblePlacement(any(), any(), any()))
        .thenReturn(Optional.of(new SpaceRelations.Placement(UUID.randomUUID(), null, null)));
    when(access.lockVisiblePlacement(any(), any(), any()))
        .thenAnswer(
            invocation -> new SpaceRelations.Placement(invocation.getArgument(2), null, null));
    when(access.lockWritablePlacement(any(), any(), any()))
        .thenAnswer(
            invocation -> new SpaceRelations.Placement(invocation.getArgument(2), null, null));
    return access;
  }

  /**
   * 能力目录由宿主组合；模块测试用可替换目录的 Mockito 替身，使「冻结绑定只按同一定义执行」可被真实断言。
   *
   * <p>生产 source Bean 由 Platform 组合根提供，本替身只服务模块测试；替身本身以 Bean 形式暴露，模块测试据此断言租用生命周期。
   */
  @Bean
  TestCanvasFunctionCatalogSource testCanvasFunctionCatalogSource(
      List<CanvasFunctionAdapter> adapters) {
    return new TestCanvasFunctionCatalogSource(CanvasFunctionCatalog.from(adapters));
  }

  @Bean
  PluginCanvasFunctionCatalogSource canvasFunctionCatalogSource(
      TestCanvasFunctionCatalogSource testSource) {
    return testSource.source();
  }

  /**
   * 宿主 Storage 的 Blob 引用释放适配。
   *
   * <p>生产实现由 Platform 注入；模块测试的 Storage 替身通过 JDBC 按 {@code storage_blob.ref_count}
   * 语义释放，使资源删除和引用释放的同事务行为可被断言。
   */
  @Bean
  CanvasBlobReleaser canvasBlobReleaser(JdbcTemplate jdbc) {
    StorageBlobManager manager = mock(StorageBlobManager.class);
    // 与 Storage releaseOnce 的单语句不变式一致：ref_count 归零后状态由其派生为 DELETING。
    when(manager.release(any()))
        .thenAnswer(
            invocation ->
                jdbc.update(
                        "update storage_blob set ref_count = ref_count - 1"
                            + " where id = ? and ref_count >= 1",
                        invocation.getArgument(0, UUID.class))
                    == 1);
    return new CanvasBlobReleaser(manager);
  }

  /** 生产 Blob 事实由平台适配提供；模块测试用可写入事实的替身。 */
  @Bean
  TestBlobAccess testBlobAccess() {
    return new TestBlobAccess();
  }

  @Bean
  PlatformCanvasFunctionBlobAccess canvasFunctionBlobAccess(TestBlobAccess testBlobAccess) {
    return testBlobAccess.access();
  }

  /** 宿主撤权查询由 Platform 提供；独立 Canvas 测试用替身占位。 */
  @Bean
  HarnessRevocationQuery canvasTestHarnessRevocationQuery() {
    return mock(HarnessRevocationQuery.class);
  }

  @Bean
  CanvasUploadOwnership canvasUploadOwnership() {
    return mock(CanvasUploadOwnership.class);
  }

  @Bean
  PluginPromptTasks pluginPromptTasks() {
    return mock(PluginPromptTasks.class);
  }

  @Bean
  CanvasBlobResourceMaterializer canvasBlobResourceMaterializer() {
    return mock(CanvasBlobResourceMaterializer.class);
  }

  @Bean
  Clock canvasTestClock() {
    return Clock.systemUTC();
  }

  /**
   * Function worker executor 依赖的上下文快照工厂。
   *
   * <p>生产 Bean 由 web 组合根提供。模块测试使用官方工厂和隔离注册表，不改写进程级 ContextRegistry。
   */
  @Bean
  ContextSnapshotFactory canvasTestContextSnapshotFactory() {
    return ContextSnapshotFactory.builder()
        .contextRegistry(new ContextRegistry())
        .clearMissing(true)
        .build();
  }
}
