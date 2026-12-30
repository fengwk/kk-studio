package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.harness.environment.capability.EnvironmentCapabilityTransport;
import fun.fengwk.kkstudio.harness.spi.ToolExecutionAuthorization;
import fun.fengwk.kkstudio.harness.tool.HarnessCatalog;
import fun.fengwk.kkstudio.platform.catalog.tool.DirectPluginToolCatalog;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.admission.HarnessExecutionAdmissionProperties;
import fun.fengwk.kkstudio.platform.harness.tool.permission.PermissionEvaluator;
import fun.fengwk.kkstudio.platform.harness.tool.permission.ToolSettingsProvider;
import fun.fengwk.kkstudio.platform.pluginhost.resource.PluginExecutionStorage;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;
import fun.fengwk.kkstudio.platform.storage.service.StorageUploadService;

import java.time.Clock;
import java.time.Duration;
import java.util.function.IntSupplier;

/** {@link ToolExecutionGateway} 的并发准入与配置 bean 装配。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HarnessExecutionAdmissionProperties.class)
public class HarnessToolGatewayConfiguration {

  @Bean(name = "toolExecutionAdmission")
  public ConcurrencyAdmission toolExecutionAdmission(
      HarnessExecutionAdmissionProperties properties) {
    return new ConcurrencyAdmission(properties.getTool());
  }

  /**
   * 生产 {@link ToolExecutionGateway}：本方法从 SystemSettings 解析输出硬上限与 Gateway 过载重试间隔，各以一个 live supplier
   * 传入，每次都从 {@link SystemSettingsSnapshot} 现读（{@code tool.maxOutputMib} 与 {@code
   * tool.toolGatewayOverloadRetryMillis}）。
   */
  @Bean
  public ToolExecutionGateway toolExecutionGateway(
      HarnessCatalog harnessCatalog,
      EnvironmentCapabilityTransport capabilityTransport,
      PermissionEvaluator permissionEvaluator,
      ToolSettingsProvider toolSettingsProvider,
      StorageUploadService storageUploadService,
      SystemSettingsSnapshot systemSettingsSnapshot,
      @Qualifier("toolExecutionAdmission") ConcurrencyAdmission admission,
      Clock clock,
      IdGenerator idGenerator,
      DirectPluginToolCatalog directTools,
      PluginExecutionStorage pluginStorage,
      ToolExecutionAuthorization authorization) {
    IntSupplier outputLimitBytes =
        () -> Math.multiplyExact(systemSettingsSnapshot.get().tool().maxOutputMib(), 1_048_576);
    return new ToolExecutionGateway(
        harnessCatalog,
        capabilityTransport,
        permissionEvaluator,
        toolSettingsProvider,
        new StorageUploadToolResourceStager(storageUploadService),
        outputLimitBytes,
        () ->
            Duration.ofMillis(systemSettingsSnapshot.get().tool().toolGatewayOverloadRetryMillis()),
        clock,
        admission,
        idGenerator,
        directTools,
        pluginStorage,
        authorization);
  }
}
