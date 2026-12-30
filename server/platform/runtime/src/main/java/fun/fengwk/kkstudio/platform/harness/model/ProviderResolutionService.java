package fun.fengwk.kkstudio.platform.harness.model;

import org.springframework.util.function.SingletonSupplier;

import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.model.provider.ModelCallTimeoutPolicy;
import fun.fengwk.kkstudio.harness.model.provider.ModelProvider;
import fun.fengwk.kkstudio.harness.model.provider.ProviderRequest;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 把内存 {@link ProviderRequest} 解析为可直接调用的 {@link ModelProvider}、传输用 {@link ModelCallTimeoutPolicy}
 * 与最终有效 {@link ProviderRequest}。
 *
 * <p>实现必须在每次 Model attempt 开始时按 {@code request.model().providerRef()} 与 {@code modelRef}
 * 的稳定资产引用读取当前 Provider 与 Model 行，验证 {@code turnIdentity} 的原始授权未被撤销、资产所有者为原始 Turn 的 Agent 所有者、Model
 * 与 Provider 同主且 Model 绑定该 Provider，并确认当前 {@code ProviderType} 等于冻结值。每次尝试使用当前端点、凭据和超时配置，沿用规划期冻结的
 * wire model 与缓存策略。在持久 deadline 封顶传输超时之后创建 {@link ModelProvider}。
 */
public interface ProviderResolutionService {

  ResolvedExecution resolve(
      TurnIdentity turnIdentity, ProviderType frozenType, ProviderRequest request);

  /** 冻结的解析结果：包含最终有效 {@link ProviderRequest}、私有的 Provider opener 与非敏感的 timeout policy。 */
  final class ResolvedExecution {

    private final SingletonSupplier<ProviderRequest> effectiveRequest;
    private final ModelCallTimeoutPolicy timeoutPolicy;
    private final Function<ModelCallTimeoutPolicy, ModelProvider> providerOpener;

    ResolvedExecution(
        Supplier<ProviderRequest> effectiveRequest,
        ModelCallTimeoutPolicy timeoutPolicy,
        Function<ModelCallTimeoutPolicy, ModelProvider> providerOpener) {
      this.effectiveRequest =
          SingletonSupplier.of(Objects.requireNonNull(effectiveRequest, "effectiveRequest"));
      this.timeoutPolicy = Objects.requireNonNull(timeoutPolicy, "timeoutPolicy");
      this.providerOpener = Objects.requireNonNull(providerOpener, "providerOpener");
    }

    /** 取得并发名额后首次调用才物化媒体，transport 复用同一份有效请求。 */
    public ProviderRequest effectiveRequest() {
      return effectiveRequest.obtain();
    }

    public ModelCallTimeoutPolicy timeoutPolicy() {
      return timeoutPolicy;
    }

    ModelProvider openProvider(ModelCallTimeoutPolicy effectiveTimeoutPolicy) {
      return Objects.requireNonNull(
          providerOpener.apply(
              Objects.requireNonNull(effectiveTimeoutPolicy, "effectiveTimeoutPolicy")),
          "providerOpener returned null");
    }
  }
}
