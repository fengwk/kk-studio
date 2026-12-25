package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import java.util.Objects;
import java.util.UUID;

/** 一个待完成的交互式认证 attempt：只有 nonce 摘要、prepare 时的配置修订与选定 region。 */
public record PluginAuthAttemptRow(
    UUID ownerUserId, String pluginId, String nonceHash, long configVersion, String region) {

  public PluginAuthAttemptRow {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(nonceHash, "nonceHash");
    Objects.requireNonNull(region, "region");
  }
}
