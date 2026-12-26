package fun.fengwk.kkstudio.platform.harness.model;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.harness.model.provider.impl.factory.SseModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpSseTransport;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.admission.HarnessExecutionAdmissionProperties;
import fun.fengwk.kkstudio.platform.settings.OutboundHttpConfiguration;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 生产 {@code ModelExecution} 适配器的 Spring 装配。
 *
 * <p>Provider I/O 运行在 Java 21 虚拟线程上。executor 是 Spring 拥有的基础设施资源，随应用上下文 关闭；它只承载阻塞的 Provider
 * 调用，绝不承载持久化 actor 续体。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HarnessExecutionAdmissionProperties.class)
@Import(OutboundHttpConfiguration.class)
public class ModelExecutionConfiguration {

  @Bean(name = "modelExecutionAdmission")
  public ConcurrencyAdmission modelExecutionAdmission(
      HarnessExecutionAdmissionProperties properties) {
    return new ConcurrencyAdmission(properties.getModel());
  }

  /** 生产环境流式传输巡检专用的 daemon 调度器，随应用上下文关闭。 */
  @Bean(name = "modelExecutionWatchdogScheduler", destroyMethod = "shutdownNow")
  public ScheduledExecutorService modelExecutionWatchdogScheduler() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("model-watchdog-", 0L).daemon(true).factory());
  }

  @Bean
  public ModelProviderFactory modelProviderFactory(
      @Qualifier("modelExecutionRequestSender") HttpRequestSender requestSender,
      @Qualifier("modelExecutionWatchdogScheduler") ScheduledExecutorService scheduler) {
    return new SseModelProviderFactory(new HttpSseTransport(requestSender, scheduler));
  }

  /** Catalog 添加模型时查询 Provider 模型列表；复用同一策略化请求发送器。 */
  @Bean
  public ProviderModelDiscovery providerModelDiscovery(
      @Qualifier("modelExecutionRequestSender") HttpRequestSender requestSender) {
    return new ProviderModelDiscovery(requestSender, Duration.ofSeconds(15));
  }

  @Bean
  @ConditionalOnMissingBean
  public Clock modelExecutionClock() {
    return Clock.systemUTC();
  }

  /**
   * 生产 {@link PlatformModelGateway}：与测试共用唯一构造器。Busy 重试延迟是 live supplier——每次 {@code Busy} 判定从
   * SystemSettingsSnapshot 现读 {@code tool.modelGatewayBusyRetryMillis}。
   */
  @Bean
  public PlatformModelGateway platformModelGateway(
      ProviderResolutionService providerResolution,
      SystemSettingsSnapshot systemSettingsSnapshot,
      @Qualifier("modelExecutionAdmission") ConcurrencyAdmission admission) {
    return new PlatformModelGateway(
        providerResolution,
        () -> Duration.ofMillis(systemSettingsSnapshot.get().tool().modelGatewayBusyRetryMillis()),
        admission);
  }
}
