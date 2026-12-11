package fun.fengwk.kkstudio.platform.daemon;

import java.util.List;

/**
 * Daemon 当前运行状态：实际运行版本、更新快照、基础配置状态与 capability 配置状态。
 *
 * <p>{@code daemonVersion} 始终来自 Daemon 上报，不能用更新目标版本填补；无更新时 {@code update} 必须明确为 null。 {@code
 * configuration} 为空表示该 Daemon 尚未上报 foundation 配置状态；capability 配置状态由当前连接单独跟踪。
 */
public record DaemonRuntimeStatus(
    String daemonVersion,
    DaemonUpdateProgress update,
    DaemonConfigurationStatus configuration,
    List<DaemonCapabilityConfigurationStatus> capabilityConfigurations) {

  public DaemonRuntimeStatus {
    daemonVersion = DaemonReadyMetadata.validateDaemonVersion(daemonVersion);
    capabilityConfigurations = List.copyOf(capabilityConfigurations);
  }

  public DaemonRuntimeStatus(
      String daemonVersion, DaemonUpdateProgress update, DaemonConfigurationStatus configuration) {
    this(daemonVersion, update, configuration, List.of());
  }

  /** 仅含版本与更新状态；配置状态明确未知。 */
  public DaemonRuntimeStatus(String daemonVersion, DaemonUpdateProgress update) {
    this(daemonVersion, update, null, List.of());
  }
}
