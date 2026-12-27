package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import java.util.Objects;
import java.util.UUID;

/**
 * 一个待完成的交互式认证 attempt：nonceHash（待认领挑战）与 claimHash（已认领凭据）恰有一个非空，附 prepare 配置修订与选定 region。
 *
 * <p>认领以原子条件更新清空 {@code nonceHash} 并写入 {@code claimHash}；{@link #toString()} 不输出任何摘要。
 */
public record PluginAuthAttemptRow(
    UUID ownerUserId,
    String pluginId,
    String nonceHash,
    String claimHash,
    long configVersion,
    String region) {

  public PluginAuthAttemptRow {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(region, "region");
    if ((nonceHash == null) == (claimHash == null)) {
      throw new IllegalArgumentException("exactly one of nonceHash or claimHash must be non-null");
    }
  }

  /** 新建持有公开挑战摘要的待认领 attempt。 */
  public static PluginAuthAttemptRow challenge(
      UUID ownerUserId, String pluginId, String nonceHash, long configVersion, String region) {
    return new PluginAuthAttemptRow(ownerUserId, pluginId, nonceHash, null, configVersion, region);
  }

  @Override
  public String toString() {
    return "PluginAuthAttemptRow[pluginId="
        + pluginId
        + ", configVersion="
        + configVersion
        + ", region="
        + region
        + "]";
  }
}
