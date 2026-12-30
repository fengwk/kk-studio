package fun.fengwk.kkstudio.platform.harness.tool.gateway;

import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.spi.ToolGateway;
import fun.fengwk.kkstudio.harness.tool.Tool;
import fun.fengwk.kkstudio.harness.tool.ToolExecutionRequest;
import fun.fengwk.kkstudio.harness.tool.ToolOutcome;
import fun.fengwk.kkstudio.harness.tool.ToolResult;
import fun.fengwk.kkstudio.platform.catalog.tool.ToolBindingMismatchException;
import fun.fengwk.kkstudio.platform.harness.admission.ConcurrencyAdmission;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * 一次已准入的本地工具执行：在调用方线程上阻塞调用 {@link Tool#execute}，并把结果与异常交给共享终态装配。
 *
 * <p>本 Run 独占并发租约，只由 {@link #close()} 释放。
 */
final class GatewayRun extends AbstractToolRun {

  private final Tool tool;
  private final ToolExecutionRequest request;
  private final ToolBinding binding;
  private final ConcurrencyAdmission.Lease admissionLease;

  GatewayRun(
      Tool tool,
      ToolExecutionRequest request,
      ToolResultFinalizer finalizer,
      ToolBinding binding,
      ConcurrencyAdmission.Lease admissionLease) {
    super(finalizer, binding.descriptor().name(), request.call().id());
    this.tool = Objects.requireNonNull(tool, "tool");
    this.request = Objects.requireNonNull(request, "request");
    this.binding = binding;
    this.admissionLease = Objects.requireNonNull(admissionLease, "admissionLease");
  }

  @Override
  protected ToolGateway.Completion invoke(Consumer<ToolResult> progress) {
    try {
      return complete(tool.execute(request, progress));
    } catch (InterruptedException interrupted) {
      return ToolErrorClassifier.cancelled();
    } catch (ToolBindingMismatchException mismatch) {
      return ToolErrorClassifier.fail(
          ToolExecutionGateway.bindingError(binding, mismatch.reason()));
    } catch (DirectPluginTool.Rejected refusal) {
      return ToolErrorClassifier.fail(refusal.error());
    } catch (RuntimeException error) {
      return ToolErrorClassifier.classify(toolName(), error);
    }
  }

  @Override
  protected void release() {
    try {
      if (tool instanceof DirectPluginTool direct) {
        direct.close();
      }
    } finally {
      admissionLease.close();
    }
  }

  private ToolGateway.Completion complete(ToolOutcome outcome) {
    if (outcome == null) {
      return completion(null);
    }
    return completion(outcome.result());
  }
}
