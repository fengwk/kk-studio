package fun.fengwk.kkstudio.platform.harness.model;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderAdapter;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.model.FrozenModelIdentity;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderConfigurationCodec;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 按当前 {@code provider} 行解析每次 Model attempt 的 Provider。
 *
 * <p>每次 {@link #resolve} 都从冻结的 owner/provider UUID 读取最新 Provider 行，并在创建 adapter 前校验 providerType 等于
 * invocation 冻结值。endpoint、credential 与 timeout 配置按 attempt-time 当前值生效，删除后确定性 not found。Provider 与
 * Model owner 不一致时拒绝解析。
 *
 * <p>持久 request 中已有的 cache control（retention 与 session key）在规划期冻结，执行期原样沿用，不按当前 {@code
 * provider.configJson} 重新规范化；具体到各协议的 cache 参数映射由 Adapter 完成。
 */
@Component
public final class DatabaseProviderResolutionService implements ProviderResolutionService {

  private final ProviderRepository providerRepository;
  private final ProviderConfigurationCodec providerConfigurationCodec;
  private final Map<ProviderType, ProviderFactory> providerFactories;
  private final ProviderResourceMaterializer resourceMaterializer;

  public DatabaseProviderResolutionService(
      ProviderRepository providerRepository,
      ProviderConfigurationCodec providerConfigurationCodec,
      Map<ProviderType, ProviderFactory> providerFactories,
      ProviderResourceMaterializer resourceMaterializer) {
    this.providerRepository = Objects.requireNonNull(providerRepository, "providerRepository");
    this.providerConfigurationCodec =
        Objects.requireNonNull(providerConfigurationCodec, "providerConfigurationCodec");
    this.providerFactories =
        Map.copyOf(Objects.requireNonNull(providerFactories, "providerFactories"));
    this.resourceMaterializer =
        Objects.requireNonNull(resourceMaterializer, "resourceMaterializer");
  }

  @Override
  public ResolvedExecution resolve(ProviderType frozenType, ProviderRequest request) {
    Objects.requireNonNull(frozenType, "frozenType");
    Objects.requireNonNull(request, "request");
    FrozenModelIdentity providerIdentity =
        FrozenModelIdentity.decode(request.model().providerName());
    FrozenModelIdentity modelIdentity = FrozenModelIdentity.decode(request.model().modelName());
    if (!providerIdentity.ownerUserId().equals(modelIdentity.ownerUserId())) {
      throw new IllegalArgumentException("provider and model owners do not match");
    }
    Provider provider =
        providerRepository.getById(providerIdentity.ownerUserId(), providerIdentity.assetId());
    if (provider == null) {
      throw new IllegalArgumentException("provider not found");
    }
    if (!providerIdentity.ownerUserId().equals(provider.ownerUserId())
        || !providerIdentity.assetId().equals(provider.id())) {
      throw new IllegalArgumentException("provider identity does not match frozen identity");
    }
    String providerName = provider.name();
    ProviderType providerType = provider.providerType();
    if (providerType == null) {
      throw new IllegalArgumentException("provider type must not be null");
    }
    if (providerType != frozenType) {
      throw new IllegalArgumentException(
          "provider type drift: frozen=" + frozenType + " current=" + providerType);
    }
    ProviderFactory factory =
        Optional.ofNullable(providerFactories.get(providerType))
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "ProviderFactory is not registered for " + providerType));
    ModelCallTimeoutPolicy timeoutPolicy;
    try {
      timeoutPolicy = providerConfigurationCodec.readTimeoutPolicy(provider.configJson());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("cannot parse provider configuration for " + providerName);
    }
    String baseUrl = provider.baseUrl();
    // 准入期验证 endpoint 非空白：确定性失败在 resolve 阶段暴露，而不是推迟到 transport。
    new ProviderDescriptor(providerName, providerType, baseUrl, timeoutPolicy);
    ProviderAdapter adapter;
    try {
      adapter = factory.create(provider.credential());
    } catch (RuntimeException error) {
      throw new IllegalArgumentException("cannot create provider adapter for " + providerName);
    }
    if (adapter == null) {
      throw new IllegalArgumentException(
          "ProviderFactory returned null adapter for " + providerName);
    }
    if (adapter.providerType() != providerType) {
      throw new IllegalArgumentException(
          "ProviderFactory returned adapter type "
              + adapter.providerType()
              + " for "
              + providerType);
    }
    ProviderRequest effectiveRequest =
        new ProviderRequest(
            request.model(),
            request.variant(),
            request.outputTokens(),
            request.systemInstruction(),
            // 每次 attempt 物化 durable Resource：durable 请求只含 blobId/name/preview，内联 media 仅存在于有效请求。
            // 内联媒体能力来自当前 adapter，输入能力与大小校验必须在发送前完成。
            resourceMaterializer.materialize(
                request.messages(), request.model().inputModalities(), adapter.mediaCapabilities()),
            request.tools(),
            // cache control 已在规划期冻结（retention + session key）；执行期不按当前 capability 重新规范化。
            request.cacheControl(),
            request.baselineHasClientTools());
    return new ResolvedExecution(
        effectiveRequest,
        timeoutPolicy,
        effectiveTimeoutPolicy -> {
          ProviderDescriptor descriptor =
              new ProviderDescriptor(providerName, providerType, baseUrl, effectiveTimeoutPolicy);
          ModelProvider modelProvider;
          try {
            modelProvider = adapter.create(descriptor);
          } catch (RuntimeException error) {
            throw new IllegalArgumentException("cannot create ModelProvider for " + providerName);
          }
          if (modelProvider == null) {
            throw new IllegalArgumentException(
                "cannot create ModelProvider for " + providerName + ": null provider");
          }
          return modelProvider;
        },
        // 请求体预览与 openProvider 共用同一 adapter 与同一 descriptor 语义；未实现预览的 adapter 原样抛出
        // UnsupportedOperationException，由调用方显式拒绝。
        bodyRequest -> {
          ProviderDescriptor descriptor =
              new ProviderDescriptor(providerName, providerType, baseUrl, timeoutPolicy);
          return adapter.encodeRequestBody(bodyRequest, descriptor);
        });
  }
}
