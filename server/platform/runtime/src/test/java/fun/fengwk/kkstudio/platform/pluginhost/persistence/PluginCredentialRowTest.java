package fun.fengwk.kkstudio.platform.pluginhost.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;

import java.time.Instant;
import java.util.UUID;

/** {@link PluginCredentialRow} 的租约判定、持久状态校验与去敏输出。 */
class PluginCredentialRowTest {

  private static final UUID OWNER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");

  /** 只有尚未过期的租约才算刷新在途；过期租约在投影上直接降级为结果未知。 */
  @Test
  void refreshingAndExpiredLeaseProjection() {
    assertFalse(row(null).refreshing(NOW));
    assertFalse(row(null).refreshLeaseExpired(NOW));
    assertEquals(PluginCredentialStatus.CONNECTED, row(null).projection(NOW).status());

    assertFalse(row(NOW).refreshing(NOW));
    assertTrue(row(NOW).refreshLeaseExpired(NOW));
    assertEquals(PluginCredentialStatus.REFRESH_UNCERTAIN, row(NOW).projection(NOW).status());
    assertEquals(
        PluginCredentialRow.LEASE_EXPIRED_ERROR, row(NOW).projection(NOW).lastRefreshError());

    assertTrue(row(NOW.plusSeconds(1)).refreshing(NOW));
    assertFalse(row(NOW.plusSeconds(1)).refreshLeaseExpired(NOW));
    assertEquals(
        PluginCredentialStatus.CONNECTED, row(NOW.plusSeconds(1)).projection(NOW).status());
  }

  /** 租约 token 与截止时间必须成对出现。 */
  @Test
  void rejectsHalfPopulatedRefreshLease() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialRow(
                OWNER,
                UUID.randomUUID(),
                "p",
                "{}",
                PluginCredentialKind.INTERACTIVE,
                "CN",
                NOW.plusSeconds(60),
                NOW,
                PluginCredentialStatus.CONNECTED,
                null,
                null,
                UUID.randomUUID(),
                null,
                0L));
  }

  /** 投影态 NOT_CONNECTED 不能作为持久状态。 */
  @Test
  void rejectsTheProjectionOnlyStatus() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PluginCredentialRow(
                OWNER,
                UUID.randomUUID(),
                "p",
                "{}",
                PluginCredentialKind.STATIC_KEY,
                null,
                null,
                null,
                PluginCredentialStatus.NOT_CONNECTED,
                null,
                null,
                null,
                null,
                0L));
  }

  /** toString 绝不输出载荷。 */
  @Test
  void toStringRedactsThePayload() {
    assertFalse(row(null).toString().contains("secret"));
  }

  private static PluginCredentialRow row(Instant leaseUntil) {
    return new PluginCredentialRow(
        OWNER,
        UUID.randomUUID(),
        "p",
        "{\"token\":\"secret\"}",
        PluginCredentialKind.INTERACTIVE,
        "CN",
        NOW.plusSeconds(60),
        NOW,
        PluginCredentialStatus.CONNECTED,
        null,
        null,
        leaseUntil == null ? null : UUID.randomUUID(),
        leaseUntil,
        1L);
  }
}
