package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.id.Uuids;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicy;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.settings.SystemSettings;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsTestFixture;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** 生产 HTTP 策略解析：Provider 覆盖优先于系统名单，省略继承、空数组禁用。 */
class HarnessRuntimeConfigurationHttpPolicyTest {

  private final Map<String, ModelHttpErrorPolicy> policies = new HashMap<>();

  @Test
  void providerOverrideTakesPriorityOverSystemList() {
    policies.put(ref("p-override"), new ModelHttpErrorPolicy(List.of(500)));
    ModelHttpErrorPolicy policy = policyFor("p-override");

    assertTrue(policy.allowsRetry(500));
    assertFalse(policy.allowsRetry(429));
  }

  @Test
  void missingOverrideInheritsSystemList() {
    policies.put(ref("p-inherit"), null);
    ModelHttpErrorPolicy policy = policyFor("p-inherit");

    assertTrue(policy.allowsRetry(429));
    assertFalse(policy.allowsRetry(500));
  }

  @Test
  void emptyOverrideDisablesHttpRetry() {
    policies.put(ref("p-disable"), new ModelHttpErrorPolicy(List.of()));
    ModelHttpErrorPolicy policy = policyFor("p-disable");

    assertFalse(policy.allowsRetry(429));
    assertFalse(policy.allowsRetry(500));
  }

  @Test
  void unknownProviderFallsBackToSystemList() {
    assertTrue(policyFor("missing").allowsRetry(429));
  }

  /** live 路径绝不允许 null/blank 冻结身份；未知资产引用才按“继承系统名单”处理。 */
  @Test
  void invalidProviderRefMustNotEnterLivePath() {
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply(null));
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply("  "));
    assertThrows(IllegalArgumentException.class, () -> policyFunction().apply("owner:asset"));
  }

  /** 只读 Provider 仓库替身：只返回 HTTP 策略覆盖，不读取 Provider 凭据。 */
  private ProviderRepository repository() {
    ProviderRepository repository = mock(ProviderRepository.class);
    when(repository.findHttpRetryPolicy(nullable(String.class)))
        .thenAnswer(
            invocation -> {
              String ref = invocation.getArgument(0);
              Uuids.parseCanonical(ref, "providerRef");
              return Optional.ofNullable(policies.get(ref));
            });
    return repository;
  }

  private ModelHttpErrorPolicy policyFor(String providerName) {
    return policyFunction()
        .apply(providerName == null || providerName.isBlank() ? providerName : ref(providerName));
  }

  private Function<String, ModelHttpErrorPolicy> policyFunction() {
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

  private static String ref(String name) {
    return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
  }
}
