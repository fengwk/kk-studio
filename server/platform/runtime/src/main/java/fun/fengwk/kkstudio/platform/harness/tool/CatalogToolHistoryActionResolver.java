package fun.fengwk.kkstudio.platform.harness.tool;

import org.springframework.stereotype.Component;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.contributor.api.HarnessCatalog;
import fun.fengwk.kkstudio.harness.contributor.api.ToolContribution;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderRequest;
import fun.fengwk.kkstudio.harness.contributor.api.ToolHistoryRenderer;
import fun.fengwk.kkstudio.harness.spi.ToolHistoryActionResolver;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.platform.catalog.tool.FrozenToolBindingVerifier;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolBindingMismatchException;

import java.util.Objects;
import java.util.Optional;

/**
 * 基于当前目录的 {@link ToolHistoryActionResolver}：按 binding 严格取回其 Tool，再调用可选渲染器。
 *
 * <p>工具已不存在或定义与 binding 不一致时返回 empty，让 Runtime 回退到中性描述；没有渲染器的工具同样返回 empty。目录读取、
 * 渲染器自身的未分类失败不属于降级范围，原样上抛。
 */
@Component
public class CatalogToolHistoryActionResolver implements ToolHistoryActionResolver {

  private final HarnessCatalog harnessCatalog;

  public CatalogToolHistoryActionResolver(HarnessCatalog harnessCatalog) {
    this.harnessCatalog = Objects.requireNonNull(harnessCatalog, "harnessCatalog");
  }

  @Override
  public Optional<String> resolve(ToolBinding binding, ToolCall call) {
    Objects.requireNonNull(binding, "binding");
    Objects.requireNonNull(call, "call");
    if (!call.toolName().equals(binding.descriptor().name())) {
      return Optional.empty();
    }
    try {
      ToolContribution contribution = FrozenToolBindingVerifier.require(harnessCatalog, binding);
      Optional<ToolHistoryRenderer> renderer = contribution.tool().historyRenderer();
      if (renderer.isEmpty()) {
        return Optional.empty();
      }
      return renderer.get().render(new ToolHistoryRenderRequest(call, binding.environmentName()));
    } catch (ToolBindingMismatchException ignored) {
      return Optional.empty();
    }
  }
}
