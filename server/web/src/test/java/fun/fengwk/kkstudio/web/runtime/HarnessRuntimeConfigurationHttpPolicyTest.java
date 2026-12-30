package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** 生产 HTTP 策略解析：Provider 覆盖优先于系统名单，省略继承、空数组禁用。 */
class HarnessRuntimeConfigurationHttpPolicyTest {

  private final Map<Long, ModelHttpErrorPolicy> policies = new HashMap<>();

  @Test
  void providerOverrideTakesPriorityOverSystemList() {
    policies.put(9007199254740992L, new ModelHttpErrorPolicy(List.of(500)));
    ModelHttpErrorPolicy policy = policyFunction().apply(9007199254740992L);

    assertTrue(policy.allowsRetry(500));
    assertFalse(policy.allowsRetry(429));
  }

  @Test
  void missingOverrideInheritsSystemList() {
    policies.put(9007199254740993L, null);
    ModelHttpErrorPolicy policy = policyFunction().apply(9007199254740993L);

    assertTrue(policy.allowsRetry(429));
    assertFalse(policy.allowsRetry(500));
  }

  @Test
  void emptyOverrideDisablesHttpRetry() {
    policies.put(9007199254740994L, new ModelHttpErrorPolicy(List.of()));
    ModelHttpErrorPolicy policy = policyFunction().apply(9007199254740994L);

    assertFalse(policy.allowsRetry(429));
    assertFalse(policy.allowsRetry(500));
  }

  @Test
  void unknownProviderFallsBackToSystemList() {
    assertTrue(policyFunction().apply(9007199254740995L).allowsRetry(429));
  }

  /** live 路径绝不允许 缺少或非正 冻结身份；未知资产引用才按“继承系统名单”处理。 */
  @Test
  void invalidProviderRefMustNotEnterLivePath() {
    assertThrows(NullPointerException.class, () -> policyFunction().apply(null));
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply(0L));
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply(-1L));
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply(Long.MIN_VALUE));
  }

  /** 只读 Provider 仓库替身：只返回 HTTP 策略覆盖，不读取 Provider 凭据。 */
  private ProviderRepository repository() {
    ProviderRepository repository = mock(ProviderRepository.class);
    when(repository.findHttpRetryPolicy(nullable(Long.class)))
        .thenAnswer(
            invocation -> {
              Long ref = invocation.getArgument(0);
              DecimalLongs.requirePositive(ref, "providerRef");
              return Optional.ofNullable(policies.get(ref));
            });
    return repository;
  }

  private Function<Long, ModelHttpErrorPolicy> policyFunction() {
    return new HarnessProcessorConfiguration()
        .modelHttpErrorPolicyProvider(
            SystemSettingsTestFixture.snapshot(settingsWithRetryList(List.of(429))), repository());
  }

  private static SystemSettings settingsWithRetryList(List<Integer> retryStatusCodes) {
    SystemSettings.AiRuntime ai = SystemSettingsTestFixture.DEFAULT.aiRuntime();
    return new SystemSettings(
        SystemSettingsTestFixture.DEFAULT.tool(),
        new SystemSettings.AiRuntime(
            ai.retryMaxRetries(),
            ai.retryBackoffStrategy(),
            ai.retryBaseDelayMillis(),
            ai.retryMaxDelayMillis(),
            ai.compactionKeepRecentTokens(),
            ai.subagentMaxDepth(),
            ai.subagentMaxConcurrency(),
            ai.subagentMaxTotalConcurrency(),
            ai.jobWaitReminderMinutes(),
            retryStatusCodes),
        SystemSettingsTestFixture.DEFAULT.environment(),
        SystemSettingsTestFixture.DEFAULT.backendNetwork(),
        SystemSettingsTestFixture.DEFAULT.storageMedia(),
        SystemSettingsTestFixture.DEFAULT.mux(),
        SystemSettingsTestFixture.DEFAULT.advanced());
  }
}
