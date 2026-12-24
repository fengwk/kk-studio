package fun.fengwk.kkstudio.canvas.infra;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.canvas.CanvasUploadOwnership;
import fun.fengwk.kkstudio.canvas.infra.dto.CanvasDtoMapper;
import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRuntimeProperties;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasBlobResourceMaterializer;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasPluginPromptTaskOriginAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.CanvasResourceUrlService;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasFunctionBlobAccess;
import fun.fengwk.kkstudio.canvas.infra.platform.PlatformCanvasUploadOwnership;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasBlobReleaser;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasFunctionRunStateCodec;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasQueryService;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionResourcePinRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasFunctionRunRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasResourceRepository;
import fun.fengwk.kkstudio.canvas.infra.postgresql.PostgresqlCanvasStore;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.storage.persistence.StorageBlobRepository;
import fun.fengwk.kkstudio.platform.storage.s3.S3StorageService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.time.Duration;

/**
 * Canvas 与平台全局 Blob 的适配装配：Function 读取冻结原件、输出物化与 Resource 行删除时的引用释放。
 *
 * <p>与 Canvas 运行时（{@code CanvasInfraAutoConfiguration}）分开装配，使 Canvas 模块测试可以只加载运行时本身。插件 Function 目录的
 * source 由 web 组合根基于插件运行时构造。
 */
@AutoConfiguration
public class CanvasPlatformAutoConfiguration {

  @Bean
  public CanvasPluginPromptTaskOriginAccess canvasPluginPromptTaskOriginAccess(
      JdbcClient jdbc, CanvasFunctionRunStateCodec stateCodec) {
    return new CanvasPluginPromptTaskOriginAccess(jdbc, stateCodec);
  }

  @Bean
  public CanvasUploadOwnership canvasUploadOwnership(
      StorageUploadService uploadService, StorageBlobManager blobManager) {
    return new PlatformCanvasUploadOwnership(uploadService, blobManager);
  }

  @Bean
  public CanvasResourceUrlService canvasResourceUrlService(
      CanvasQueryService queryService,
      StorageBlobRepository blobRepository,
      StorageBlobManager blobManager,
      SpaceAccess chatSpaceAccess) {
    return new CanvasResourceUrlService(queryService, blobRepository, blobManager, chatSpaceAccess);
  }

  /** DTO 媒体事实依赖平台 Storage，不随独立 Canvas 运行时装配。 */
  @Bean
  public CanvasDtoMapper canvasDtoMapper(StorageBlobManager blobManager) {
    return new CanvasDtoMapper(blobManager);
  }

  @Bean
  public PlatformCanvasFunctionBlobAccess canvasFunctionBlobAccess(
      S3StorageService storageService,
      StorageBlobManager blobManager,
      CanvasFunctionRuntimeProperties properties) {
    return new PlatformCanvasFunctionBlobAccess(
        storageService, blobManager, Duration.ofMillis(properties.getBlobReadBudgetMillis()));
  }

  @Bean
  public CanvasBlobResourceMaterializer canvasBlobResourceMaterializer(
      StorageUploadService uploadService,
      StorageBlobManager blobManager,
      PostgresqlCanvasStore canvasStore,
      PostgresqlCanvasFunctionRunRepository runRepository,
      PostgresqlCanvasFunctionResourcePinRepository pinRepository,
      PostgresqlCanvasResourceRepository resourceRepository,
      TransactionTemplate transactionTemplate) {
    return new CanvasBlobResourceMaterializer(
        uploadService,
        blobManager,
        canvasStore,
        runRepository,
        pinRepository,
        resourceRepository,
        transactionTemplate);
  }

  /**
   * Canvas Resource 行删除与 Blob 引用释放必须同事务：{@link StorageBlobManager#release} 是 MANDATORY 事务内的引用减一，减到
   * 0 时只把行切换为 DELETING，对象字节由 Storage 维护任务在事务外回收。无法释放时抛出异常，使外层 Canvas 事务整体回滚。
   */
  @Bean
  public CanvasBlobReleaser canvasBlobReleaser(StorageBlobManager blobManager) {
    return new CanvasBlobReleaser(blobManager);
  }
}
