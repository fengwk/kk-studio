package fun.fengwk.kkstudio.platform.harness.task;

import com.fasterxml.jackson.annotation.JsonFormat;

import fun.fengwk.kkstudio.common.number.DecimalLongs;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.platform.daemon.DaemonHostInfo;
import fun.fengwk.kkstudio.platform.daemon.DaemonOperatingSystem;

import java.util.Objects;

/**
 * 单次普通模型调用冻结的当前 Environment prompt 上下文：Environment 路由身份、name 与操作系统。
 *
 * <p>name 与 route identity 只来自 Environment 稳定记录；{@code operatingSystem} 只来自连接行保留的最近一次 READY
 * payload，从未 READY 时为 null，绝不从 Platform 主机回退。未选择 Environment 时上下文只保留空身份。
 */
public record CurrentEnvironmentContext(
    @JsonFormat(shape = JsonFormat.Shape.STRING) Long environmentId,
    String environmentName,
    DaemonOperatingSystem operatingSystem) {

  public CurrentEnvironmentContext {
    environmentName = environmentName == null ? null : environmentName.strip();
    if (environmentId == null) {
      if (environmentName != null || operatingSystem != null) {
        throw new IllegalArgumentException("unselected environment context must not carry facts");
      }
    } else {
      DecimalLongs.requirePositive(environmentId, "environmentId");
      if (environmentName == null || environmentName.isEmpty()) {
        throw new IllegalArgumentException("selected environment context must carry a name");
      }
    }
  }

  /** 未选择 Environment：不携带任何宿主事实。 */
  public static CurrentEnvironmentContext none() {
    return new CurrentEnvironmentContext(null, null, null);
  }

  /** 已选择的 Environment：name 来自 Environment 自身，operatingSystem 只来自最近一次 READY payload。 */
  public static CurrentEnvironmentContext selected(
      EnvironmentId environmentId, String environmentName, DaemonHostInfo hostFacts) {
    Objects.requireNonNull(environmentId, "environmentId");
    return new CurrentEnvironmentContext(
        environmentId.value(),
        environmentName,
        hostFacts == null ? null : hostFacts.operatingSystem());
  }
}
