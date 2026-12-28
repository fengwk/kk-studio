package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialProjection;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** {@code plugin_credential} 的一行；{@code payloadJson} 是秘密，任何投影都不得返回。 */
public record PluginCredentialRow(
    UUID ownerUserId,
    UUID generation,
    String pluginId,
    String payloadJson,
    PluginCredentialKind authKind,
    String region,
    Instant expiresAt,
    Instant nextRefreshAt,
    PluginCredentialStatus status,
    Instant lastRefreshedAt,
    String lastRefreshError,
    UUID refreshLeaseToken,
    Instant refreshLeaseUntil,
    long version) {

  public static final String LEASE_EXPIRED_ERROR =
      "plugin credential refresh lease expired before a result was observed";
  public static final String GENERATION_ADVANCED_ERROR =
      "plugin credential generation advanced while a refresh was in flight";

  public PluginCredentialRow {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Objects.requireNonNull(generation, "generation");
    Objects.requireNonNull(pluginId, "pluginId");
    Objects.requireNonNull(payloadJson, "payloadJson");
    Objects.requireNonNull(authKind, "authKind");
    Objects.requireNonNull(status, "status");
    if (authKind == PluginCredentialKind.DEEP_LINK
        ? (region == null || expiresAt == null || nextRefreshAt == null)
        : (region != null || expiresAt != null || nextRefreshAt != null)) {
      throw new IllegalArgumentException("credential route metadata does not match authKind");
    }
    if (!status.isPersisted()) {
      throw new IllegalArgumentException("status must be a persisted credential status");
    }
    if ((refreshLeaseToken == null) != (refreshLeaseUntil == null)) {
      throw new IllegalArgumentException(
          "refreshLeaseToken and refreshLeaseUntil must be present or absent together");
    }
  }

  /** 刷新租约是否仍被持有且未过期。 */
  public boolean refreshing(Instant now) {
    Objects.requireNonNull(now, "now");
    return refreshLeaseToken != null && refreshLeaseUntil.isAfter(now);
  }

  /** 是否存在已过期但尚未收敛的刷新租约。 */
  public boolean refreshLeaseExpired(Instant now) {
    Objects.requireNonNull(now, "now");
    return refreshLeaseToken != null && !refreshLeaseUntil.isAfter(now);
  }

  /** 结合当前时刻的只读投影：扫描间隙内已过期的刷新租约直接按结果未知返回，不冒充健康凭据。 */
  public PluginCredentialProjection projection(Instant now) {
    if (refreshLeaseExpired(now)
        && (status == PluginCredentialStatus.CONNECTED
            || status == PluginCredentialStatus.REFRESH_FAILED)) {
      return new PluginCredentialProjection(
          PluginCredentialStatus.REFRESH_UNCERTAIN,
          region,
          expiresAt,
          nextRefreshAt,
          lastRefreshedAt,
          lastRefreshError != null ? lastRefreshError : LEASE_EXPIRED_ERROR);
    }
    return new PluginCredentialProjection(
        status, region, expiresAt, nextRefreshAt, lastRefreshedAt, lastRefreshError);
  }

  @Override
  public String toString() {
    return "PluginCredentialRow[pluginId="
        + pluginId
        + ", status="
        + status
        + ", version="
        + version
        + "]";
  }
}
