package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import java.util.Objects;
import java.util.UUID;

/**
 * 一个待完成的交互式认证 attempt：阶段、公开挑战摘要（CHALLENGE）、内部认领摘要（CLAIMED）、prepare 时的配置修订与选定 region。
 *
 * <p>{@code nonceHash} 始终是原始挑战摘要，认领后不再可用来发起认领；{@code claimHash} 仅在 {@link
 * PluginAuthAttemptStage#CLAIMED} 阶段存在并用于一次性消费。
 */
public record PluginAuthAttemptRow(
    UUID ownerUserId,
    String pluginId,
    PluginAuthAttemptStage stage,
    String nonceHash,
    String claimHash,
    long configVersion,
    String region) {

  public PluginAuthAttemptRow {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(stage, "stage");
    Objects.requireNonNull(nonceHash, "nonceHash");
    Objects.requireNonNull(region, "region");
    if ((stage == PluginAuthAttemptStage.CHALLENGE) != (claimHash == null)) {
      throw new IllegalArgumentException("claimHash presence must match the attempt stage");
    }
  }

  /** 新建处于 CHALLENGE 阶段的 attempt。 */
  public static PluginAuthAttemptRow challenge(
      UUID ownerUserId, String pluginId, String nonceHash, long configVersion, String region) {
    return new PluginAuthAttemptRow(
        ownerUserId,
        pluginId,
        PluginAuthAttemptStage.CHALLENGE,
        nonceHash,
        null,
        configVersion,
        region);
  }
}
