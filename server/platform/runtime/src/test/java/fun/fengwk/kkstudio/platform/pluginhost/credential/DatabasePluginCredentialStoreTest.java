package fun.fengwk.kkstudio.platform.pluginhost.credential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialProjection;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableReason;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/** {@link DatabasePluginCredentialStore} 按状态、刷新租约与本地时限判定凭据可用性。 */
class DatabasePluginCredentialStoreTest {

  private static final UUID OWNER_USER_ID = new UUID(0, 2);
  private static final UUID GENERATION = new UUID(0, 1);
  private static final String PLUGIN_ID = "test.plugin";
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");
  private static final String PAYLOAD = "{\"token\":\"secret\"}";

  private final PluginCredentialRepository repository = mock(PluginCredentialRepository.class);
  private final DatabasePluginCredentialStore store =
      new DatabasePluginCredentialStore(repository, Clock.fixed(NOW, ZoneOffset.UTC));

  /** 没有凭据行时投影为未连接，读取以 NOT_CONNECTED 拒绝。 */
  @Test
  void missingRowIsNotConnected() {
    when(repository.find(OWNER_USER_ID, PLUGIN_ID)).thenReturn(Optional.empty());

    assertEquals(PluginCredentialStatus.NOT_CONNECTED, projection().status());
    verify(repository).find(OWNER_USER_ID, PLUGIN_ID);
    assertReason(PluginCredentialUnavailableReason.NOT_CONNECTED);
  }

  /** CONNECTED 与 REFRESH_FAILED 在时限内都返回带版本的快照；投影不含载荷。 */
  @Test
  void usableStatusesResolveToASnapshot() {
    for (PluginCredentialStatus status :
        new PluginCredentialStatus[] {
          PluginCredentialStatus.CONNECTED, PluginCredentialStatus.REFRESH_FAILED
        }) {
      when(repository.find(OWNER_USER_ID, PLUGIN_ID))
          .thenReturn(Optional.of(row(status, NOW.plusSeconds(60), null)));

      assertEquals(
          new PluginCredentialSnapshot(
              GENERATION,
              PLUGIN_ID,
              PluginCredentialKind.INTERACTIVE,
              "CN",
              NOW.plusSeconds(60),
              3L,
              PAYLOAD),
          resolve());
      assertEquals(status, projection().status());
      assertEquals("CN", projection().region());
    }
  }

  /** 静态密钥没有过期时刻，始终可用。 */
  @Test
  void staticKeyWithoutExpiryResolves() {
    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(
            Optional.of(
                new PluginCredentialRow(
                    OWNER_USER_ID,
                    GENERATION,
                    PLUGIN_ID,
                    PAYLOAD,
                    PluginCredentialKind.STATIC_KEY,
                    null,
                    null,
                    null,
                    PluginCredentialStatus.CONNECTED,
                    null,
                    null,
                    null,
                    null,
                    0L)));

    assertEquals(PAYLOAD, resolve().payloadJson());
  }

  /** 刷新在途、需重新认证、结果未知与已过期分别以对应原因拒绝。 */
  @Test
  void unusableRowsAreRejectedWithTheirReason() {
    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(
            Optional.of(
                row(PluginCredentialStatus.CONNECTED, NOW.plusSeconds(60), NOW.plusSeconds(5))));
    assertReason(PluginCredentialUnavailableReason.AUTH_REFRESHING);

    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(Optional.of(row(PluginCredentialStatus.REAUTH_REQUIRED, null, null)));
    assertReason(PluginCredentialUnavailableReason.REAUTH_REQUIRED);

    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(Optional.of(row(PluginCredentialStatus.REFRESH_UNCERTAIN, null, null)));
    assertReason(PluginCredentialUnavailableReason.REFRESH_UNCERTAIN);

    // 扫描间隙内租约已过期但尚未写库收敛时，即使 expiresAt 仍在未来也必须按 REFRESH_UNCERTAIN 拒绝，绝不当作健康凭据返回。
    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(
            Optional.of(
                row(PluginCredentialStatus.CONNECTED, NOW.plusSeconds(60), NOW.minusSeconds(1))));
    assertReason(PluginCredentialUnavailableReason.REFRESH_UNCERTAIN);
    assertEquals(PluginCredentialStatus.REFRESH_UNCERTAIN, projection().status());

    // 无刷新租约但到达本地过期时刻即不可用。
    when(repository.find(OWNER_USER_ID, PLUGIN_ID))
        .thenReturn(Optional.of(row(PluginCredentialStatus.CONNECTED, NOW, null)));
    assertReason(PluginCredentialUnavailableReason.EXPIRED);
  }

  /** 调用期拒绝只作废读取时的那一版，并忽略插件提供的诊断文本。 */
  @Test
  void rejectUsedTargetsTheReadVersion() {
    PluginCredentialSnapshot snapshot =
        new PluginCredentialSnapshot(
            GENERATION,
            PLUGIN_ID,
            PluginCredentialKind.INTERACTIVE,
            "CN",
            NOW.plusSeconds(60),
            3L,
            PAYLOAD);
    when(repository.rejectUsed(
            OWNER_USER_ID,
            PLUGIN_ID,
            GENERATION,
            3L,
            DatabasePluginCredentialStore.AUTH_REJECTED_ERROR))
        .thenReturn(true);

    assertTrue(
        store.rejectUsed(
            OWNER_USER_ID, snapshot, "provider diagnostic payload=synthetic-non-echo"));
    store.rejectUsed(OWNER_USER_ID, snapshot, "another synthetic diagnostic");
    verify(repository, times(2))
        .rejectUsed(
            OWNER_USER_ID,
            PLUGIN_ID,
            GENERATION,
            3L,
            DatabasePluginCredentialStore.AUTH_REJECTED_ERROR);
  }

  private PluginCredentialProjection projection() {
    return repository
        .find(OWNER_USER_ID, PLUGIN_ID)
        .map(row -> row.projection(NOW))
        .orElseGet(PluginCredentialProjection::notConnected);
  }

  private PluginCredentialSnapshot resolve() {
    Plugin plugin = mock(Plugin.class);
    when(plugin.descriptor()).thenReturn(new PluginDescriptor(PLUGIN_ID, "Fixture", "1"));
    when(plugin.authenticationSpec()).thenReturn(new PluginAuthSpec.None());
    doAnswer(
            ignored ->
                repository
                    .find(OWNER_USER_ID, PLUGIN_ID)
                    .map(row -> new PluginCredentialRepository.ConfiguredCredential(1L, "{}", row)))
        .when(repository)
        .findConfigured(OWNER_USER_ID, PLUGIN_ID);
    return store.scope(OWNER_USER_ID, plugin, new PluginConfig(1L, "{}")).resolve();
  }

  private void assertReason(PluginCredentialUnavailableReason reason) {
    PluginCredentialUnavailableException error =
        assertThrows(PluginCredentialUnavailableException.class, () -> resolve());
    assertEquals(reason, error.reason());
  }

  private static PluginCredentialRow row(
      PluginCredentialStatus status, Instant expiresAt, Instant leaseUntil) {
    return new PluginCredentialRow(
        OWNER_USER_ID,
        GENERATION,
        PLUGIN_ID,
        PAYLOAD,
        PluginCredentialKind.INTERACTIVE,
        "CN",
        expiresAt == null ? NOW.plusSeconds(60) : expiresAt,
        NOW.plusSeconds(30),
        status,
        null,
        null,
        leaseUntil == null ? null : UUID.randomUUID(),
        leaseUntil,
        3L);
  }
}
