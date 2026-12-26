package fun.fengwk.kkstudio.platform.settings;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import fun.fengwk.kkstudio.harness.api.retry.InvocationRetryBackoffStrategy;
import fun.fengwk.kkstudio.harness.api.retry.ModelHttpErrorPolicyTestFixture;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionAction;
import fun.fengwk.kkstudio.platform.settings.permission.PermissionRule;

import java.util.List;
import java.util.Map;

/** Test-only default aggregate mirroring the single seed row owned by {@code V1__schema.sql}. */
public final class SystemSettingsTestFixture {

  public static final SystemSettings.Tool TOOL =
      new SystemSettings.Tool(
          Map.of(
              "write", List.of(new PermissionRule("*", PermissionAction.ASK)),
              "edit", List.of(new PermissionRule("*", PermissionAction.ASK)),
              "shell", List.of(new PermissionRule("*", PermissionAction.ASK))),
          16,
          5_000L,
          5_000L);

  public static final SystemSettings.AiRuntime AI_RUNTIME =
      new SystemSettings.AiRuntime(
          3,
          InvocationRetryBackoffStrategy.EXPONENTIAL,
          2_000L,
          60_000L,
          20_000,
          2,
          10,
          0,
          50,
          ModelHttpErrorPolicyTestFixture.DEFAULT_RETRY_STATUS_CODES);

  public static final SystemSettings.Environment ENVIRONMENT =
      new SystemSettings.Environment(60_000L);

  public static final SystemSettings.BackendNetwork BACKEND_NETWORK =
      new SystemSettings.BackendNetwork(null, "localhost,127.*,::1", "");

  public static final SystemSettings.StorageMedia STORAGE_MEDIA =
      new SystemSettings.StorageMedia(
          86_400L, 1_800L, 3_600L, 30_000L, 512, 80, ImageInputTier.P1080, 20);

  public static final SystemSettings.Mux MUX =
      new SystemSettings.Mux(List.of("stun:stun.cloudflare.com:3478"), 0);

  public static final SystemSettings.Advanced ADVANCED =
      new SystemSettings.Advanced(
          30_000L,
          10_000L,
          1_000L,
          1_000L,
          1_000L,
          1_000L,
          512,
          2L * 1024 * 1024,
          10_000L,
          20_000L,
          5_000L,
          1_000L);

  public static final SystemSettings DEFAULT =
      new SystemSettings(
          TOOL, AI_RUNTIME, ENVIRONMENT, BACKEND_NETWORK, STORAGE_MEDIA, MUX, ADVANCED);

  private SystemSettingsTestFixture() {}

  /** 不读数据库的测试快照：版本从 -1 起，后续权威回读不受起始版本阻挡。 */
  public static SystemSettingsSnapshot snapshot(SystemSettings settings) {
    SystemSettingsRepository repository = mock(SystemSettingsRepository.class);
    when(repository.get())
        .thenReturn(new SystemSettingsRepository.SystemSettingsRecord(settings, -1L, null, null));
    return new SystemSettingsSnapshot(repository);
  }

  /** 通过生产版本门控替换配置，保留当前快照版本。 */
  public static void replace(SystemSettingsSnapshot snapshot, SystemSettings settings) {
    snapshot.replaceIfNotOlder(
        new SystemSettingsRepository.SystemSettingsRecord(
            settings, snapshot.version(), null, null));
  }
}
