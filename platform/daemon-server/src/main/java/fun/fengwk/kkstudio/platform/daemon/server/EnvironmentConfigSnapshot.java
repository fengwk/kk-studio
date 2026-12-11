package fun.fengwk.kkstudio.platform.daemon.server;

import com.google.protobuf.ByteString;

import fun.fengwk.kkstudio.platform.daemon.protocol.DaemonConfiguration;

import java.util.Map;
import java.util.Objects;

/**
 * 一张 Environment 卡片的权威配置快照。
 *
 * <p>{@code version} 是卡片 CAS 版本，也是 foundation 与 capability 配置快照的公共版本；{@code config} 直接使用控制协议生成的不可变
 * {@link DaemonConfiguration}，而 capability-owned 配置以不透明 protobuf bytes 按 capability id 索引。
 */
public record EnvironmentConfigSnapshot(
    long version, DaemonConfiguration config, Map<String, ByteString> capabilityConfigs) {

  public EnvironmentConfigSnapshot {
    config = Objects.requireNonNull(config, "config");
    capabilityConfigs = Map.copyOf(Objects.requireNonNull(capabilityConfigs, "capabilityConfigs"));
    if (version < 0L) {
      throw new IllegalArgumentException("version must be non-negative");
    }
  }

  public EnvironmentConfigSnapshot(long version, DaemonConfiguration config) {
    this(version, config, Map.of());
  }
}
