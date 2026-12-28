package fun.fengwk.kkstudio.platform.pluginhost.credential;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthHandler;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthRejectedException;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialRefresher;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginRenewalNotSentException;
import fun.fengwk.kkstudio.platform.pluginhost.PluginProperties;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@link PluginCredentialRefreshService} 按类型化结果终结刷新，并以租约与版本防止迟到覆盖。 */
class PluginCredentialRefreshServiceTest {

  private static final String PLUGIN_ID = "deeplink.plugin";
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");
  private static final String OLD_PAYLOAD = "{\"token\":\"old\"}";
  private static final String NEW_PAYLOAD = "{\"token\":\"new\"}";

  private final PluginCredentialRepository repository = mock(PluginCredentialRepository.class);
  private final PluginProperties properties = new PluginProperties();
  private PluginCredentialRefresher refresher;

  /** 没有可刷新 Plugin 时不访问数据库。 */
  @Test
  void skipsTheDatabaseWhenNoPluginRefreshes() {
    PluginCredentialRefreshService service =
        new PluginCredentialRefreshService(
            new PluginRegistry(List.of()), repository, properties, clock());

    assertEquals(0, service.refreshOnce());
    assertEquals(Optional.empty(), service.earliestRefreshAt());
    verifyNoInteractions(repository);
  }

  /** 即使 StaticKey 插件意外提供 refresher，认证策略也决定它不进入自动刷新。 */
  @Test
  void staticKeyPolicyNeverRefreshesEvenWithRefresherBean() {
    Plugin staticPlugin =
        new Plugin() {
          @Override
          public PluginDescriptor descriptor() {
            return new PluginDescriptor("static.plugin", "Static", "1.0");
          }

          @Override
          public PluginConfigSchema configurationSchema() {
            return TestPluginFixtures.EMPTY_SCHEMA;
          }

          @Override
          public PluginAuthSpec authenticationSpec() {
            return new PluginAuthSpec.StaticKey("apiKey", Set.of());
          }

          @Override
          public Optional<PluginCredentialRefresher> refresher() {
            return Optional.of(
                snapshot -> {
                  throw new AssertionError("static credential must never be refreshed");
                });
          }

          @Override
          public PluginInstance configure(PluginConfig config, PluginContext context) {
            return TestPluginFixtures.emptyInstance();
          }
        };
    PluginCredentialRefreshService service =
        new PluginCredentialRefreshService(
            new PluginRegistry(List.of(staticPlugin)), repository, properties, clock());

    assertEquals(0, service.refreshOnce());
    assertEquals(Optional.empty(), service.earliestRefreshAt());
    verifyNoInteractions(repository);
  }

  /** 成功刷新以租约和版本 CAS 替换凭据；没有到期行时结束扫描。 */
  @Test
  void successReplacesTheCredential() {
    PluginCredentialMaterial material =
        new PluginCredentialMaterial(
            PluginCredentialKind.DEEP_LINK,
            "CN",
            NOW.plusSeconds(3600),
            NOW.plusSeconds(1800),
            NEW_PAYLOAD);
    refresher = snapshot -> material;
    PluginCredentialRow claimed = claimed();
    when(repository.claimDue(eq(List.of(PLUGIN_ID)), any(), any(UUID.class)))
        .thenReturn(Optional.of(claimed), Optional.empty());
    when(repository.ownsUnexpiredLease(claimed)).thenReturn(true);
    when(repository.finalizeSuccess(
            claimed, NEW_PAYLOAD, "CN", NOW.plusSeconds(3600), NOW.plusSeconds(1800), NOW))
        .thenReturn(true);

    assertEquals(1, service().refreshOnce());
    verify(repository, times(2))
        .markExpiredLeasesUncertain(
            List.of(PLUGIN_ID),
            "plugin credential refresh lease expired before a result was observed");
    verify(repository, times(2))
        .claimDue(
            eq(List.of(PLUGIN_ID)),
            eq(properties.getRefresh().getLeaseDuration()),
            any(UUID.class));
  }

  /** 每轮领取前都会收敛在上一轮刷新期间过期的租约；本轮刚领取但发请求前已过期的租约也会立即收敛。 */
  @Test
  void convergesExpiredLeasesBeforeEveryPassAndOnLostLease() {
    refresher =
        snapshot ->
            new PluginCredentialMaterial(
                PluginCredentialKind.DEEP_LINK,
                "CN",
                NOW.plusSeconds(3600),
                NOW.plusSeconds(1800),
                NEW_PAYLOAD);
    PluginCredentialRow first = claimed();
    PluginCredentialRow lost = claimed();
    when(repository.markExpiredLeasesUncertain(
            List.of(PLUGIN_ID), PluginCredentialRow.LEASE_EXPIRED_ERROR))
        .thenReturn(0, 1, 1);
    when(repository.claimDue(eq(List.of(PLUGIN_ID)), any(), any(UUID.class)))
        .thenReturn(Optional.of(first), Optional.of(lost));
    when(repository.ownsUnexpiredLease(first)).thenReturn(true);
    when(repository.finalizeSuccess(
            first, NEW_PAYLOAD, "CN", NOW.plusSeconds(3600), NOW.plusSeconds(1800), NOW))
        .thenReturn(true);
    when(repository.ownsUnexpiredLease(lost)).thenReturn(false);

    assertEquals(3, service().refreshOnce());
    verify(repository, times(3))
        .markExpiredLeasesUncertain(List.of(PLUGIN_ID), PluginCredentialRow.LEASE_EXPIRED_ERROR);
  }

  /** 认证拒绝转为需重新登录，未发出延迟重试，其余异常收敛为结果未知。 */
  @Test
  void typedFailuresMapToTheirStatus() {
    assertFailure(
        snapshot -> {
          throw new PluginAuthRejectedException(
              "diagnostic payload=synthetic-non-echo", new IllegalStateException("cause"));
        },
        PluginCredentialStatus.REAUTH_REQUIRED,
        NOW.plusSeconds(60),
        "plugin credential was rejected");
    assertFailure(
        snapshot -> {
          throw new PluginRenewalNotSentException(
              "diagnostic payload=synthetic-non-echo", new IllegalStateException("cause"));
        },
        PluginCredentialStatus.REFRESH_FAILED,
        NOW.plus(properties.getRefresh().getPollDelay()),
        "plugin credential renewal was not sent");
    assertFailure(
        snapshot -> {
          throw new IllegalStateException("diagnostic payload=synthetic-non-echo");
        },
        PluginCredentialStatus.REFRESH_UNCERTAIN,
        NOW.plusSeconds(60),
        "plugin credential renewal failed with an unknown outcome");
  }

  /** 已收到但不可用的结果（换了 region、已过期、下次刷新时间已过或非交互）不替换旧凭据。 */
  @Test
  void unusableRenewalsAreRetriedWithoutReplacingTheCredential() {
    for (PluginCredentialMaterial material :
        List.of(
            new PluginCredentialMaterial(
                PluginCredentialKind.DEEP_LINK,
                "US",
                NOW.plusSeconds(3600),
                NOW.plusSeconds(1800),
                NEW_PAYLOAD),
            new PluginCredentialMaterial(
                PluginCredentialKind.DEEP_LINK, "CN", NOW, NOW, NEW_PAYLOAD),
            new PluginCredentialMaterial(
                PluginCredentialKind.DEEP_LINK,
                "CN",
                NOW.plusSeconds(3600),
                NOW.minusSeconds(30),
                NEW_PAYLOAD),
            new PluginCredentialMaterial(
                PluginCredentialKind.STATIC_KEY, null, null, null, NEW_PAYLOAD))) {
      assertFailure(
          snapshot -> material,
          PluginCredentialStatus.REFRESH_FAILED,
          NOW.plus(properties.getRefresh().getPollDelay()),
          "plugin credential renewal returned an unusable credential");
    }
  }

  /** 发出请求前租约已不属于自己时不调用刷新器。 */
  @Test
  void lostLeaseStopsBeforeCallingTheRefresher() {
    refresher = mock(PluginCredentialRefresher.class);
    PluginCredentialRow claimed = claimed();
    when(repository.claimDue(any(), any(), any(UUID.class))).thenReturn(Optional.of(claimed));

    assertEquals(0, service().refreshOnce());
    verifyNoInteractions(refresher);
  }

  /** 单次扫描最多终结固定数量的行；最早刷新时刻来自仓储。 */
  @Test
  void boundsPassesAndReportsTheEarliestRefresh() {
    refresher =
        snapshot -> {
          throw new PluginRenewalNotSentException(
              "diagnostic payload=synthetic-non-echo", new IllegalStateException("cause"));
        };
    PluginCredentialRow claimed = claimed();
    when(repository.claimDue(any(), any(), any(UUID.class))).thenReturn(Optional.of(claimed));
    when(repository.ownsUnexpiredLease(claimed)).thenReturn(true);
    when(repository.finalizeFailure(eq(claimed), any(), any(), anyString())).thenReturn(true);
    when(repository.earliestRefreshAt(List.of(PLUGIN_ID)))
        .thenReturn(Optional.of(NOW.plusSeconds(5)));

    PluginCredentialRefreshService service = service();
    assertEquals(PluginCredentialRefreshService.MAX_REFRESH_PASSES, service.refreshOnce());
    assertEquals(Optional.of(NOW.plusSeconds(5)), service.earliestRefreshAt());
  }

  private void assertFailure(
      PluginCredentialRefresher failing,
      PluginCredentialStatus status,
      Instant nextRefreshAt,
      String error) {
    refresher = failing;
    PluginCredentialRow claimed = claimed();
    when(repository.claimDue(any(), any(), any(UUID.class)))
        .thenReturn(Optional.of(claimed), Optional.empty());
    when(repository.ownsUnexpiredLease(claimed)).thenReturn(true);
    when(repository.finalizeFailure(claimed, status, nextRefreshAt, error)).thenReturn(true);

    assertEquals(1, service().refreshOnce());
    verify(repository, never()).finalizeSuccess(any(), any(), any(), any(), any(), any());
  }

  private PluginCredentialRefreshService service() {
    return new PluginCredentialRefreshService(
        new PluginRegistry(List.of(new DeepLinkPlugin())), repository, properties, clock());
  }

  private static Clock clock() {
    return Clock.fixed(NOW, ZoneOffset.UTC);
  }

  private static PluginCredentialRow claimed() {
    return new PluginCredentialRow(
        UUID.randomUUID(),
        UUID.randomUUID(),
        PLUGIN_ID,
        OLD_PAYLOAD,
        PluginCredentialKind.DEEP_LINK,
        "CN",
        NOW.plusSeconds(120),
        NOW.plusSeconds(60),
        PluginCredentialStatus.CONNECTED,
        null,
        null,
        UUID.randomUUID(),
        NOW.plus(Duration.ofMinutes(2)),
        4L);
  }

  /** 声明 DeepLink 认证与刷新器的最小 Plugin。 */
  private final class DeepLinkPlugin implements Plugin {

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "DeepLink", "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.EMPTY_SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.DeepLink(List.of("CN", "US"));
    }

    @Override
    public Optional<PluginAuthHandler> authHandler() {
      return Optional.of(mock(PluginAuthHandler.class));
    }

    @Override
    public Optional<PluginCredentialRefresher> refresher() {
      return Optional.of(snapshot -> refresher.refresh(snapshot));
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }
  }
}
