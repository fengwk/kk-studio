package fun.fengwk.kkstudio.canvas.infra;

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.canvas.infra.function.CanvasFunctionRuntimeProperties;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasDocuments;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasQueryService;
import fun.fengwk.kkstudio.canvas.infra.postgresql.CanvasVersionNotifications;

/**
 * Canvas 运行时装配：PostgreSQL 持久化、codec、Function Runtime 与 revision 通知 Hub。
 *
 * <p>平台 Blob 适配在 {@code platform} 子包，由 {@link CanvasPlatformAutoConfiguration} 单独装配；扫描沿用 Spring
 * Boot 的 {@link TypeExcludeFilter}，测试专用配置只在显式导入时生效。
 *
 * <p>{@link CanvasVersionNotifications} 不带组件注解，由本配置显式注册，宿主据此注册 LISTEN 并把通知交给它。
 */
@ComponentScan(
    excludeFilters = {
      @Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
      @Filter(
          type = FilterType.REGEX,
          pattern =
              "fun\\.fengwk\\.kkstudio\\.canvas\\.infra\\.(platform\\..*|CanvasPlatformAutoConfiguration)")
    })
@Import(CanvasDocuments.class)
@EnableConfigurationProperties(CanvasFunctionRuntimeProperties.class)
@Configuration(proxyBeanMethods = false)
public class CanvasInfraAutoConfiguration {

  @Bean
  public CanvasVersionNotifications canvasVersionNotifications(
      CanvasQueryService canvasQueryService) {
    return new CanvasVersionNotifications(canvasQueryService);
  }
}
