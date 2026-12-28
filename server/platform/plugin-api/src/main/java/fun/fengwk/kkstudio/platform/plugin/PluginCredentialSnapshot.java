package fun.fengwk.kkstudio.platform.plugin;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 一次调用所需的凭据快照：只有 Plugin 侧调用与刷新路径能看到它。
 *
 * <p>形态由 {@code kind} 显式决定而非猜测 region：{@link PluginCredentialKind#DEEP_LINK} 携带 region 与 {@code
 * expiresAt}，{@link PluginCredentialKind#STATIC_KEY} 两者都为 {@code null}。{@code generation}
 * 标识行的生命周期，{@code version} 是读取时的行版本，调用期认证拒绝以两者做 CAS，因此迟到的拒绝不会作废已经替换的新凭据。{@link #toString()} 省略
 * {@code payloadJson}。
 */
public record PluginCredentialSnapshot(
    UUID generation,
    String pluginId,
    PluginCredentialKind kind,
    String region,
    Instant expiresAt,
    long version,
    String payloadJson) {

  public PluginCredentialSnapshot {
    Objects.requireNonNull(generation, "generation");
    Objects.requireNonNull(kind, "kind");
    pluginId = Objects.requireNonNull(pluginId, "pluginId");
    payloadJson = Objects.requireNonNull(payloadJson, "payloadJson");
    if (kind == PluginCredentialKind.DEEP_LINK
        ? (region == null || expiresAt == null)
        : (region != null || expiresAt != null)) {
      throw new IllegalArgumentException(
          "snapshot route metadata does not match its credential kind");
    }
    if (version < 0) {
      throw new IllegalArgumentException("version must not be negative");
    }
  }

  @Override
  public String toString() {
    return "PluginCredentialSnapshot[pluginId="
        + pluginId
        + ", kind="
        + kind
        + ", region="
        + region
        + ", expiresAt="
        + expiresAt
        + ", version="
        + version
        + ", payload=<redacted>]";
  }
}
