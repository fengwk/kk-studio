package fun.fengwk.kkstudio.harness.builtin.processor;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupExecution;
import fun.fengwk.kkstudio.harness.builtin.port.store.ModelGroupMemberExecution;
import fun.fengwk.kkstudio.harness.model.ModelDescriptor;
import fun.fengwk.kkstudio.harness.model.ModelInputModality;
import fun.fengwk.kkstudio.harness.model.ModelVariant;
import fun.fengwk.kkstudio.harness.model.cache.PromptCacheRetention;
import fun.fengwk.kkstudio.harness.model.provider.ModelInvocationError;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;

import java.util.List;
import java.util.Set;

/** Fill First 失败分类边界：触发码优先、普通耗尽后降级、取消/溢出绝不降级。 */
class ModelGroupFailureDeciderTest {

  private static final ModelGroupExecution GROUP =
      new ModelGroupExecution(
          id(201),
          1L,
          List.of(
              new ModelGroupMemberExecution(
                  ProviderType.OPENAI,
                  new ModelDescriptor(
                      id(301),
                      id(102),
                      "model",
                      Set.of(ModelInputModality.TEXT),
                      true,
                      true,
                      false,
                      false),
                  new ModelVariant("v1", null, PromptCacheRetention.NONE, null))),
          Set.of(429),
          30);

  @Test
  void fallbackStatusSkipsOrdinaryRetryEvenWhenBudgetRemains() {
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.TRANSIENT, "rate limited", 429);
    assertEquals(
        ModelGroupFailureDecider.Action.ADVANCE,
        ModelGroupFailureDecider.decide(error, GROUP, true, true));
  }

  @Test
  void nonFallbackRetryableUsesExistingBudgetFirst() {
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.TRANSIENT, "network", null);
    assertEquals(
        ModelGroupFailureDecider.Action.RETRY_CURRENT,
        ModelGroupFailureDecider.decide(error, GROUP, true, true));
    assertEquals(
        ModelGroupFailureDecider.Action.ADVANCE,
        ModelGroupFailureDecider.decide(error, GROUP, true, false));
  }

  @Test
  void deterministicProviderFailureWithNoRetryAdvances() {
    ModelInvocationError error =
        new ModelInvocationError(ProviderErrorKind.AUTHENTICATION, "denied", null);
    assertEquals(
        ModelGroupFailureDecider.Action.ADVANCE,
        ModelGroupFailureDecider.decide(error, GROUP, false, false));
  }

  @Test
  void cancellationAndOverflowNeverFallback() {
    assertEquals(
        ModelGroupFailureDecider.Action.DEDICATED_TERMINAL,
        ModelGroupFailureDecider.decide(
            new ModelInvocationError(ProviderErrorKind.CANCELLED, "cancelled"),
            GROUP,
            false,
            false));
    assertEquals(
        ModelGroupFailureDecider.Action.DEDICATED_TERMINAL,
        ModelGroupFailureDecider.decide(
            new ModelInvocationError(ProviderErrorKind.CONTEXT_LIMIT, "too large"),
            GROUP,
            false,
            false));
  }
}
