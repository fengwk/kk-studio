package fun.fengwk.kkstudio.platform.harness.task;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

/** CurrentEnvironmentContext 的路由身份、名称与宿主操作系统契约。 */
public class CurrentEnvironmentContextTest {

  // 测试意图: 未选择 Environment 的上下文不允许携带名称或宿主事实，none() 返回空身份。
  @Test
  public void shouldRejectFactsWithoutSelectedEnvironment() {
    CurrentEnvironmentContext none = CurrentEnvironmentContext.none();
    assertNull(none.environmentId());
    assertNull(none.environmentName());
    assertNull(none.operatingSystem());

    assertThrows(
        IllegalArgumentException.class, () -> new CurrentEnvironmentContext(null, "env", null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CurrentEnvironmentContext(null, null, DaemonOperatingSystem.LINUX));
  }

  // 测试意图: 已选 Environment 必须携带非空 name，operatingSystem 可选且缺失时保持 null。
  @Test
  public void shouldValidateSelectedEnvironmentFacts() {
    EnvironmentId envId = new EnvironmentId(nextTestId());
    assertThrows(
        IllegalArgumentException.class,
        () -> new CurrentEnvironmentContext(envId.value(), null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new CurrentEnvironmentContext(envId.value(), "   ", null));

    CurrentEnvironmentContext selected =
        new CurrentEnvironmentContext(envId.value(), "nas-dev", DaemonOperatingSystem.MACOS);
    assertEquals(envId.value(), selected.environmentId());
    assertEquals("nas-dev", selected.environmentName());
    assertEquals(DaemonOperatingSystem.MACOS, selected.operatingSystem());

    CurrentEnvironmentContext nameOnly =
        new CurrentEnvironmentContext(envId.value(), "nas-dev", null);
    assertNull(nameOnly.operatingSystem());
  }

  // 测试意图: 已选环境的 operatingSystem 只来自最近一次 READY payload，未 READY 时保持 null。
  @Test
  public void shouldMapHostOperatingSystemOnly() {
    EnvironmentId envId = new EnvironmentId(nextTestId());
    CurrentEnvironmentContext unreported =
        CurrentEnvironmentContext.selected(envId, "nas-dev", null);
    assertEquals("nas-dev", unreported.environmentName());
    assertNull(unreported.operatingSystem());

    DaemonHostInfo hostFacts =
        new DaemonHostInfo(
            DaemonOperatingSystem.LINUX,
            "America/Los_Angeles",
            "dev",
            "/home/dev",
            "/tmp/kk-studio",
            "amd64");
    CurrentEnvironmentContext reported =
        CurrentEnvironmentContext.selected(envId, "nas-dev", hostFacts);
    assertEquals(DaemonOperatingSystem.LINUX, reported.operatingSystem());
  }
}
