package fun.fengwk.kkstudio.platform.harness.model;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProviderFactory;
import fun.fengwk.kkstudio.harness.model.provider.ProviderDescriptor;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.model.Model;
import fun.fengwk.kkstudio.platform.catalog.model.ModelKind;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.Provider;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;

import java.util.Objects;
import java.util.UUID;

/**
 * 按当前 {@code provider} 与 {@code model} 行解析每次 Model attempt 的资源。
 *
 * <p>冻结请求只携带全局稳定的 Provider/Model 资产引用；每次 {@link #resolve} 按 Turn 所有者与资产 ID 读取当前行，对照原始授权与归属，并确认
 * Model 当前仍绑定该 Provider。Provider 展示名或 Model 展示名只作当前目录事实读取，不作为查找键；wire model 沿用冻结的 {@code
 * modelId}。Provider 或 Model 删除后不重建、不按名称回退。
 */
@Component
public final class DatabaseProviderResolutionService implements ProviderResolutionService {

  private final ProviderRepository providerRepository;
  private final ModelRepository modelRepository;
  private final SpaceAccess spaceAccess;
  private final ModelProviderFactory factory;
  private final ProviderResourceMaterializer resourceMaterializer;

  public DatabaseProviderResolutionService(
      ProviderRepository providerRepository,
      ModelRepository modelRepository,
      SpaceAccess spaceAccess,
      ModelProviderFactory factory,
      ProviderResourceMaterializer resourceMaterializer) {
    this.providerRepository = Objects.requireNonNull(providerRepository, "providerRepository");
    this.modelRepository = Objects.requireNonNull(modelRepository, "modelRepository");
    this.spaceAccess = Objects.requireNonNull(spaceAccess, "spaceAccess");
    this.factory = Objects.requireNonNull(factory, "factory");
    this.resourceMaterializer =
        Objects.requireNonNull(resourceMaterializer, "resourceMaterializer");
  }

  @Override
  public ResolvedExecution resolve(
      TurnIdentity turnIdentity, ProviderType frozenType, ProviderRequest request) {
    Objects.requireNonNull(turnIdentity, "turnIdentity");
    Objects.requireNonNull(frozenType, "frozenType");
    Objects.requireNonNull(request, "request");
    if (spaceAccess.revoked(turnIdentity)) {
      throw new IllegalArgumentException("turn authorization revoked");
    }
    UUID ownerUserId = turnIdentity.agent().ownerId();
    UUID providerId = Uuids.parseCanonical(request.model().providerRef(), "providerRef");
    UUID modelId = Uuids.parseCanonical(request.model().modelRef(), "modelRef");
    // Owner-scoped reads ensure foreign provider credentials are never loaded.
    Provider provider = providerRepository.getById(ownerUserId, providerId);
    if (provider == null) {
      throw new IllegalArgumentException("provider not found");
    }
    Model model = modelRepository.getById(ownerUserId, modelId);
    if (model == null || model.kind() != ModelKind.MODEL) {
      throw new IllegalArgumentException("model not found");
    }
    if (!ownerUserId.equals(provider.ownerUserId()) || !ownerUserId.equals(model.ownerUserId())) {
      throw new IllegalArgumentException("provider and model must belong to the turn agent owner");
    }
    if (!providerId.equals(model.providerId())) {
      throw new IllegalArgumentException("model provider does not match frozen provider");
    }
    String providerName = provider.name();
    ProviderType providerType = provider.providerType();
    if (providerType != frozenType) {
      throw new IllegalArgumentException(
          "provider type drift: frozen=" + frozenType + " current=" + providerType);
    }
    ModelCallTimeoutPolicy timeoutPolicy = provider.timeoutPolicy();
    String baseUrl = provider.baseUrl();
    // 准入期验证 endpoint 非空白：确定性失败在 resolve 阶段暴露，而不是推迟到 transport。
    new ProviderDescriptor(providerName, providerType, baseUrl, timeoutPolicy);
    ProviderRequest effectiveRequest =
        new ProviderRequest(
            request.model(),
            request.variant(),
            request.outputTokens(),
            request.systemInstruction(),
            // 每次 attempt 物化 durable Resource：durable 请求只含 blobId/name/preview，内联 media 仅存在于有效请求。
            // 内联媒体能力来自当前协议，输入能力与大小校验必须在发送前完成。
            resourceMaterializer.materialize(
                request.messages(),
                request.model().inputModalities(),
                providerType.mediaCapabilities()),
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

          try {
            return factory.create(descriptor, provider.credential());
          } catch (RuntimeException error) {
            throw new IllegalArgumentException("cannot create ModelProvider for " + providerName);
          }
        });
  }
}
