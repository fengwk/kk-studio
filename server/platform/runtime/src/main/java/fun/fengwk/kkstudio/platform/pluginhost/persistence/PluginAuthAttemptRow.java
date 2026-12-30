package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;

import java.util.UUID;

/** Server-only authorization attempt. Never print the hashes or verifier. */
public record PluginAuthAttemptRow(
    UUID ownerUserId,
    String pluginId,
    String nonceHash,
    String claimHash,
    long configVersion,
    String region,
    String stateHash,
    String verifier,
    PluginAuthStatus outcome) {

  public PluginAuthStatus status() {
    if (outcome != null) {
      return outcome;
    }
    return claimHash == null ? PluginAuthStatus.PENDING : PluginAuthStatus.PROCESSING;
  }

  @Override
  public String toString() {
    return "PluginAuthAttemptRow[pluginId=" + pluginId + ", status=" + status() + "]";
  }
}
