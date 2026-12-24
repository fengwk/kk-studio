package fun.fengwk.kkstudio.platform.daemon.server;

import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationError;
import fun.fengwk.kkstudio.platform.daemon.DaemonCapabilityConfigurationStatus;
import fun.fengwk.kkstudio.platform.daemon.protocol.CapabilityConfigResult;

import java.util.NavigableSet;
import java.util.Objects;
import java.util.TreeSet;

/** 单个能力的配置下发簿记：未回执版本、已应用版本与最近失败；只在拥有者的会话 stateLock 内读写。 */
final class CapabilityConfigurationState {

  private final NavigableSet<Long> outstandingVersions = new TreeSet<>();
  private Long appliedVersion;
  private DaemonCapabilityConfigurationError error;

  /** 该版本是否需要发起一次新的下发。 */
  boolean needsDelivery(long version) {
    return !(outstandingVersions.contains(version)
        || Objects.equals(appliedVersion, version)
        || (error != null && error.version() == version));
  }

  void markOutstanding(long version) {
    outstandingVersions.add(version);
  }

  /**
   * 消费一条配置回执。
   *
   * @return 该能力的对外状态是否变化（需要重新发布问题）；非本能力待回执版本或未推进状态时为 {@code false}
   */
  boolean receive(CapabilityConfigResult result) {
    if (!outstandingVersions.contains(result.getVersion())) {
      return false;
    }
    boolean latestAttempt = outstandingVersions.last() == result.getVersion();
    outstandingVersions.removeIf(version -> version <= result.getVersion());
    if (result.getCode().isEmpty()) {
      if (appliedVersion == null || result.getVersion() > appliedVersion) {
        appliedVersion = result.getVersion();
        if (error == null || error.version() < result.getVersion()) {
          error = null;
        }
        return true;
      }
      return false;
    }
    if (!latestAttempt) {
      return false;
    }
    error =
        new DaemonCapabilityConfigurationError(
            result.getVersion(),
            result.getCode(),
            result.getField().isEmpty() ? null : result.getField());
    return true;
  }

  DaemonCapabilityConfigurationStatus status(String capability) {
    return new DaemonCapabilityConfigurationStatus(capability, appliedVersion, error);
  }
}
