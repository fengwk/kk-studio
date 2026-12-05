package fun.fengwk.kkstudio.platform.harness.model;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import fun.fengwk.kkstudio.harness.builtin.port.ModelGateway;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.harness.model.provider.impl.anthropic.AnthropicProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.gemini.GeminiProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.chat.OpenAiChatProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.openai.responses.OpenAiResponsesProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.HttpRequestSender;
import fun.fengwk.kkstudio.harness.model.provider.impl.transport.JdkHttpSseTransport;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;
import fun.fengwk.kkstudio.platform.harness.configuration.HarnessExecutionAdmissionProperties;
import fun.fengwk.kkstudio.platform.settings.OutboundDestinationPolicy;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsSnapshot;

import java.net.ProxySelector;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 生产 {@code ModelExecution} 适配器的 Spring 装配。
 *
 * <p>Provider I/O 运行在 Java 21 虚拟线程上。executor 是 Spring 拥有的基础设施资源，随应用上下文 关闭；它只承载阻塞的 Provider
 * 调用，绝不承载持久化 actor 续体。
 *
 * <p>每个 {@link ProviderFactory} bean 都有稳定的唯一名称，可以独立替换而不影响其余 Provider 类型。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HarnessExecutionAdmissionProperties.class)
public class ModelExecutionConfiguration {

  @Bean(name = "modelExecutionAdmission")
  @ConditionalOnMissingBean(name = "modelExecutionAdmission")
  public ConcurrencyAdmission modelExecutionAdmission(
      HarnessExecutionAdmissionProperties properties) {
    return new ConcurrencyAdmission(properties.getModel());
  }

  /**
   * Common production HTTP sender: routes must be direct and each socket is pinned to a
   * policy-approved address.
   */
  @Bean(name = "modelExecutionRequestSender", destroyMethod = "close")
  @ConditionalOnMissingBean(name = "modelExecutionRequestSender")
  public PolicyHttpRequestSender modelExecutionRequestSender(
      @Qualifier("systemProxySelector") ProxySelector proxySelector,
      SystemSettingsSnapshot systemSettingsSnapshot) {
    return new PolicyHttpRequestSender(
        proxySelector,
        () ->
            new OutboundDestinationPolicy(
                systemSettingsSnapshot.get().backendNetwork().allowedPrivateDestinations()));
  }

  /** 生产环境流式传输巡检专用的 daemon 调度器，随应用上下文关闭。 */
  @Bean(name = "modelExecutionWatchdogScheduler", destroyMethod = "shutdownNow")
  @ConditionalOnMissingBean(name = "modelExecutionWatchdogScheduler")
  public ScheduledExecutorService modelExecutionWatchdogScheduler() {
    return Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().name("model-watchdog-", 0L).daemon(true).factory());
  }

  /** 基于共享出站 HTTP 发送器与 Watchdog 调度器的长生命周期阻塞 SSE 传输器。 */
  @Bean(name = "modelExecutionTransport")
  @ConditionalOnMissingBean(name = "modelExecutionTransport")
  public JdkHttpSseTransport modelExecutionTransport(
      @Qualifier("modelExecutionRequestSender") HttpRequestSender requestSender,
      @Qualifier("modelExecutionWatchdogScheduler") ScheduledExecutorService scheduler) {
    return new JdkHttpSseTransport(requestSender, scheduler);
  }

  /** Catalog 添加模型时查询 Provider 模型列表；复用同一策略化请求发送器。 */
  @Bean
  @ConditionalOnMissingBean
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
   * SystemSettingsSnapshot 现读 {@code tool.modelGatewayBusyRetryMillis}。任何自定义 {@link ModelGateway}
   * bean 都会抑制该默认实现。
   */
  @Bean
  @ConditionalOnMissingBean(ModelGateway.class)
  public PlatformModelGateway platformModelGateway(
      ProviderResolutionService providerResolution,
      SystemSettingsSnapshot systemSettingsSnapshot,
      @Qualifier("modelExecutionAdmission") ConcurrencyAdmission admission) {
    return new PlatformModelGateway(
        providerResolution,
        () -> Duration.ofMillis(systemSettingsSnapshot.get().tool().modelGatewayBusyRetryMillis()),
        admission);
  }

  @Bean(name = "openaiProviderFactory")
  @ConditionalOnMissingBean(name = "openaiProviderFactory")
  public ProviderFactory openaiProviderFactory(
      @Qualifier("modelExecutionTransport") JdkHttpSseTransport transport) {
    return ProviderFactory.of(
        ProviderType.OPENAI, credential -> new OpenAiChatProviderAdapter(transport, credential));
  }

  @Bean(name = "openaiResponsesProviderFactory")
  @ConditionalOnMissingBean(name = "openaiResponsesProviderFactory")
  public ProviderFactory openaiResponsesProviderFactory(
      @Qualifier("modelExecutionTransport") JdkHttpSseTransport transport) {
    return ProviderFactory.of(
        ProviderType.OPENAI_RESPONSES,
        credential -> new OpenAiResponsesProviderAdapter(transport, credential));
  }

  @Bean(name = "anthropicProviderFactory")
  @ConditionalOnMissingBean(name = "anthropicProviderFactory")
  public ProviderFactory anthropicProviderFactory(
      @Qualifier("modelExecutionTransport") JdkHttpSseTransport transport) {
    return ProviderFactory.of(
        ProviderType.ANTHROPIC, credential -> new AnthropicProviderAdapter(transport, credential));
  }

  @Bean(name = "googleProviderFactory")
  @ConditionalOnMissingBean(name = "googleProviderFactory")
  public ProviderFactory googleProviderFactory(
      @Qualifier("modelExecutionTransport") JdkHttpSseTransport transport) {
    return ProviderFactory.of(
        ProviderType.GOOGLE, credential -> new GeminiProviderAdapter(transport, credential));
  }

  @Bean
  public Map<ProviderType, ProviderFactory> providerFactories(
      ObjectProvider<ProviderFactory> providerFactoryBeans) {
    Objects.requireNonNull(providerFactoryBeans, "factories");
    Map<ProviderType, ProviderFactory> index = new LinkedHashMap<>();
    providerFactoryBeans
        .orderedStream()
        .forEach(
            factory -> {
              Objects.requireNonNull(factory, "factory");
              ProviderType type = Objects.requireNonNull(factory.providerType(), "providerType");
              if (index.putIfAbsent(type, factory) != null) {
                throw new IllegalArgumentException("duplicate ProviderFactory for " + type);
              }
            });
    return Map.copyOf(index);
  }
}
