package fun.fengwk.kkstudio.platform.daemon.server;

import java.util.Set;

/** 会话上已协商的能力选择：是否已选择、能力控制通道与启用集合，以及单连接能力状态查询；只在会话 stateLock 内读写。 */
final class NegotiatedCapabilities {

  enum CapabilityState {
    UNKNOWN,
    ENABLED,
    DISABLED,
    UNAVAILABLE
  }

  private boolean selectionApplied;
  private DaemonControlChannel capabilities;
  private Set<String> enabled = Set.of();

  boolean selectionApplied() {
    return selectionApplied;
  }

  DaemonControlChannel channel() {
    return capabilities;
  }

  Set<String> enabled() {
    return enabled;
  }

  boolean matches(DaemonControlChannel channel) {
    return capabilities == channel;
  }

  void apply(DaemonControlChannel channel, Set<String> enabled) {
    this.selectionApplied = true;
    this.capabilities = channel;
    this.enabled = enabled;
  }

  /** 能力通道关闭：保留已选择事实，清空通道与启用集合。 */
  void clear() {
    capabilities = null;
    enabled = Set.of();
  }

  CapabilityState state(String capability) {
    if (selectionApplied && capabilities == null) {
      return CapabilityState.UNAVAILABLE;
    }
    if (!selectionApplied) {
      return CapabilityState.UNKNOWN;
    }
    return enabled.contains(capability) ? CapabilityState.ENABLED : CapabilityState.DISABLED;
  }
}
