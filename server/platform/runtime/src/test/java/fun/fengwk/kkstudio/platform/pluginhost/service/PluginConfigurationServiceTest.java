package fun.fengwk.kkstudio.platform.pluginhost.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.IntegerSchema;
import fun.fengwk.kkstudio.common.schema.NumberSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthHandler;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStore;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialUnavailableException;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.InMemoryTransactionManager;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** {@link PluginConfigurationService} 的配置 CAS、秘密补丁、候选校验与提交后唤醒。 */
class PluginConfigurationServiceTest {

  private static final UUID OWNER_USER_ID = UUID.randomUUID();
  private static final String STATIC_ID = "static.plugin";
  private static final String DEEPLINK_ID = "deeplink.plugin";
  private static final String VALUES_A = "{\"endpoint\":\"https://a.example\"}";
  private static final String VALUES_B = "{\"endpoint\":\"https://b.example\"}";

  private final PluginConfigurationRepository configurations =
      mock(PluginConfigurationRepository.class);
  private final PluginCredentialRepository credentials = mock(PluginCredentialRepository.class);
  private final PluginAuthAttemptRepository authAttempts = mock(PluginAuthAttemptRepository.class);
  private final PluginAgentDependencies agentDependencies = mock(PluginAgentDependencies.class);
  private final NotificationBus notificationBus = mock(NotificationBus.class);
  private final PluginHttpClient pluginHttpClient = mock(PluginHttpClient.class);
  private final StaticKeyPlugin staticPlugin = new StaticKeyPlugin();
  private PluginConfigurationService service;

  @BeforeEach
  void setUp() {
    service =
        new PluginConfigurationService(
            new PluginRegistry(List.of(staticPlugin, new DeepLinkPlugin())),
            configurations,
            credentials,
            authAttempts,
            Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC),
            new PluginContextFactory(
                mock(PluginCredentialStore.class), () -> null, () -> null, () -> null),
            agentDependencies,
            new InMemoryTransactionManager(),
            notificationBus,
            pluginHttpClient);
    when(configurations.lock(OWNER_USER_ID, STATIC_ID))
        .thenReturn(
            Optional.of(new PluginConfigurationRow(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A)));
    when(configurations.lock(OWNER_USER_ID, DEEPLINK_ID))
        .thenReturn(Optional.of(new PluginConfigurationRow(OWNER_USER_ID, DEEPLINK_ID, 7L, "{}")));
    when(configurations.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(
            Optional.of(new PluginConfigurationRow(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A)));
    when(configurations.update(eq(OWNER_USER_ID), anyString(), anyLong(), anyString()))
        .thenReturn(true);
    when(credentials.find(eq(OWNER_USER_ID), anyString())).thenReturn(Optional.empty());
    when(credentials.lock(eq(OWNER_USER_ID), anyString()))
        .thenAnswer(call -> credentials.find(OWNER_USER_ID, call.getArgument(1)));
  }

  /** 只改普通值：CAS 写入、发布所有者通知，configure 见到候选修订。 */
  @Test
  void savesOrdinaryValuesWithoutTouchingCredentials() {
    assertEquals(4L, service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false));

    verify(agentDependencies).requireDeclaredAgents(OWNER_USER_ID, STATIC_ID, 4L, VALUES_A);
    verify(configurations).update(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A);
    verify(notificationBus).publish("plugin_changed", OWNER_USER_ID.toString());
    verify(credentials, never()).delete(any(), anyString());
    assertEquals(4L, staticPlugin.lastConfig.revision());
    verify(configurations).insertIfMissing(OWNER_USER_ID, STATIC_ID, VALUES_A);
  }

  /** 候选校验进入插件时，保存尚未开始事务，也未获取配置行锁。 */
  @Test
  void validatesBeforeStartingTheSaveTransaction() {
    staticPlugin.onConfigure =
        () -> {
          assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
          verify(configurations, never()).lock(any(), anyString());
        };

    assertEquals(4L, service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false));
    verify(configurations).lock(OWNER_USER_ID, STATIC_ID);
  }

  /** 宿主在开启保存事务或加锁前检查插件声明的目标，只返回安全诊断。 */
  @Test
  void rejectsDisallowedDestinationBeforeStartingTheSaveTransaction() throws Exception {
    URI destination = URI.create("https://a.example");
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              verify(configurations, never()).lock(any(), anyString());
              verify(credentials, never()).lock(any(), anyString());
              var failure = new DestinationException("destination blocked");
              failure.addSuppressed(new IllegalStateException(destination.toString()));
              throw failure;
            })
        .when(pluginHttpClient)
        .validate(destination);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false));
    assertEquals(DomainErrorCode.VALIDATION, failure.code());
    assertEquals(
        "Static destination rejected by outbound policy: destination blocked",
        failure.getMessage());
    assertNull(failure.getCause());
    verify(pluginHttpClient).validate(destination);
    verify(configurations, never()).update(any(), anyString(), anyLong(), anyString());
  }

  /** 凭据由无变有，或同版本凭据被换代时，不提交已经校验的候选配置。 */
  @Test
  void rejectsCredentialAppearanceOrReplacementAtTheSameVersion() {
    doReturn(Optional.of(credential("{\"apiKey\":\"new\"}")))
        .when(credentials)
        .lock(OWNER_USER_ID, STATIC_ID);
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(
                DomainException.class,
                () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false))
            .code());

    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(credential("{\"apiKey\":\"old\"}")));
    assertEquals(
        DomainErrorCode.VERSION_CONFLICT,
        assertThrows(
                DomainException.class,
                () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false))
            .code());
    verify(configurations, never()).update(any(), anyString(), anyLong(), anyString());
    verify(notificationBus, never()).publish(anyString(), anyString());
  }

  /** SET 写入只含声明字段的新载荷，候选凭据先交给 configure 校验；CLEAR 最后一个字段删除凭据。 */
  @Test
  void secretPatchWritesOrRemovesTheCredential() {
    service.configure(
        OWNER_USER_ID,
        STATIC_ID,
        3L,
        VALUES_A,
        Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "k1")),
        false);
    verify(credentials)
        .upsertConnected(OWNER_USER_ID, STATIC_ID, "{\"apiKey\":\"k1\"}", null, null, null);
    assertEquals("{\"apiKey\":\"k1\"}", staticPlugin.lastCandidate.payloadJson());
    verify(notificationBus).publish("plugin_changed", OWNER_USER_ID.toString());

    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(credential("{\"apiKey\":\"k1\"}")));
    service.configure(
        OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of("apiKey", SecretUpdate.clear()), false);
    verify(credentials).delete(OWNER_USER_ID, STATIC_ID);
    assertNull(staticPlugin.lastCandidate);
  }

  /** KEEP 保留已有声明字段，SET 只覆盖被点名的字段；载荷中未声明的内容被丢弃。 */
  @Test
  void keepRetainsDeclaredFields() {
    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(credential("{\"apiKey\":\"k1\",\"stray\":\"x\"}")));

    service.configure(
        OWNER_USER_ID,
        STATIC_ID,
        3L,
        VALUES_A,
        Map.of(
            "apiKey",
            SecretUpdate.keep(),
            "region",
            new SecretUpdate(SecretUpdate.Operation.SET, "eu")),
        false);

    verify(credentials)
        .upsertConnected(
            OWNER_USER_ID, STATIC_ID, "{\"apiKey\":\"k1\",\"region\":\"eu\"}", null, null, null);
  }

  /** 目标地址变化而未重新录入密钥时删除旧凭据；同时录入则只保留新值。 */
  @Test
  void contextChangeDropsTheOldSecret() {
    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(credential("{\"apiKey\":\"k1\",\"region\":\"eu\"}")));

    // 即使重新录入一个秘密，也不能静默丢弃其他旧字段。
    Map<String, SecretUpdate> replacement =
        Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, "k2"));
    DomainException error =
        assertThrows(
            DomainException.class,
            () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_B, replacement, false));
    assertEquals("PLUGIN_CREDENTIAL_RESET_CONFIRMATION", error.reason());
    verify(notificationBus, never()).publish(anyString(), anyString());
    verify(credentials, never()).delete(any(), anyString());

    service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_B, Map.of(), true);
    verify(credentials).delete(OWNER_USER_ID, STATIC_ID);

    service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_B, replacement, true);
    verify(credentials)
        .upsertConnected(OWNER_USER_ID, STATIC_ID, "{\"apiKey\":\"k2\"}", null, null, null);
  }

  /** 修订不匹配（读取时或 CAS 时）都是版本冲突，不发出通知。 */
  @Test
  void staleRevisionIsAConflict() {
    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, STATIC_ID, 2L, VALUES_A, null, false));

    when(configurations.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(
            Optional.of(new PluginConfigurationRow(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A)),
            Optional.of(new PluginConfigurationRow(OWNER_USER_ID, STATIC_ID, 4L, VALUES_A)));
    when(configurations.update(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A)).thenReturn(false);
    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false));
    verify(notificationBus, never()).publish(anyString(), anyString());
  }

  /** 提交原文超 64 KiB 预算即拒绝：判定对象是用户提交文本，而不是归一化后的文本。 */
  @Test
  void rejectsSubmittedValuesOverTheUtf8BudgetBeforeNormalizing() {
    String padded =
        "{"
            + " ".repeat(PluginConfig.MAX_VALUES_UTF8_BYTES)
            + "\"endpoint\":\"https://a.example\"}";

    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, padded, Map.of(), false));
    verify(configurations, never()).update(any(), anyString(), anyLong(), anyString());
  }

  /** 归一化文本按原词法保存大整数、精确小数与超范围指数，不经过 double。 */
  @Test
  void storesExactNumberTokensWithoutReserializationLoss() {
    String values =
        "{\"endpoint\":\"https://a.example\","
            + "\"maxTokens\":9007199254740993123456789,"
            + "\"temperature\":1.230000,"
            + "\"weight\":1E+1000}";

    service.configure(OWNER_USER_ID, STATIC_ID, 3L, values, Map.of(), false);

    String stored = staticPlugin.lastConfig.valuesJson();
    assertTrue(stored.contains("\"maxTokens\":9007199254740993123456789"), stored);
    assertTrue(stored.contains("\"temperature\":1.230000"), stored);
    assertTrue(stored.contains("\"weight\":1E+1000"), stored);
  }

  /** 未安装 Plugin、非法值、未声明的秘密字段、交互凭据补丁与插件拒绝都在写入前失败。 */
  @Test
  void rejectsInvalidRequestsBeforeWriting() {
    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, "ghost", 1L, "{}", Map.of(), false));
    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, "{\"endpoint\":1}", Map.of(), false));
    assertThrows(
        DomainException.class,
        () ->
            service.configure(
                OWNER_USER_ID,
                STATIC_ID,
                3L,
                VALUES_A,
                Map.of("other", new SecretUpdate(SecretUpdate.Operation.SET, "x")),
                false));
    assertThrows(
        DomainException.class,
        () ->
            service.configure(
                OWNER_USER_ID,
                DEEPLINK_ID,
                1L,
                "{}",
                Map.of("token", new SecretUpdate(SecretUpdate.Operation.SET, "x")),
                false));
    verify(configurations, never()).update(any(), anyString(), anyLong(), anyString());
    staticPlugin.reject = true;
    assertThrows(
        DomainException.class,
        () -> service.configure(OWNER_USER_ID, STATIC_ID, 3L, VALUES_A, Map.of(), false));
    verify(notificationBus, never()).publish(anyString(), anyString());
  }

  /** 登录完成写入交互凭据，断连删除凭据，二者都唤醒目录与刷新调度。 */
  @Test
  void completeAuthAndDisconnectRewriteTheCredential() {
    PluginCredentialMaterial material =
        new PluginCredentialMaterial(
            "CN",
            Instant.parse("2026-10-02T00:00:00Z"),
            Instant.parse("2026-10-01T12:00:00Z"),
            "{\"token\":\"t\"}");

    Instant now = Instant.parse("2026-10-01T12:00:00Z");
    PluginAuthAttemptRow claim =
        new PluginAuthAttemptRow(
            OWNER_USER_ID, DEEPLINK_ID, "claim-hash", 7L, "CN", now.plusSeconds(60));
    when(authAttempts.consumeClaim(claim, now)).thenReturn(true);

    service.completeAuth(claim, material);
    when(credentials.find(OWNER_USER_ID, DEEPLINK_ID))
        .thenReturn(Optional.of(credential(DEEPLINK_ID, "{\"token\":\"t\"}")));
    service.disconnect(OWNER_USER_ID, DEEPLINK_ID);

    verify(credentials)
        .upsertConnected(
            OWNER_USER_ID,
            DEEPLINK_ID,
            "{\"token\":\"t\"}",
            "CN",
            material.expiresAt(),
            material.nextRefreshAt());
    verify(authAttempts).delete(OWNER_USER_ID, DEEPLINK_ID);
    verify(credentials).delete(OWNER_USER_ID, DEEPLINK_ID);
    verify(notificationBus, times(2)).publish("plugin_changed", OWNER_USER_ID.toString());
    verify(configurations, times(2)).update(OWNER_USER_ID, DEEPLINK_ID, 7L, "{}");
    assertThrows(DomainException.class, () -> service.disconnect(OWNER_USER_ID, "ghost"));
  }

  /** Prepare 锁定当前配置修订，并将 attempt 的期限设为固定时钟后的十分钟。 */
  @Test
  void prepareAuthStoresAttemptAgainstLockedRevision() {
    Instant now = Instant.parse("2026-10-01T12:00:00Z");

    service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "public-hash", "CN");

    verify(configurations).insertIfMissing(OWNER_USER_ID, DEEPLINK_ID, "{}");
    verify(configurations).lock(OWNER_USER_ID, DEEPLINK_ID);
    verify(authAttempts)
        .replace(
            new PluginAuthAttemptRow(
                OWNER_USER_ID, DEEPLINK_ID, "public-hash", 7L, "CN", now.plusSeconds(600)),
            now);
  }

  /** 没有可锁定的配置行时拒绝创建 attempt。 */
  @Test
  void prepareAuthRejectsMissingConfiguration() {
    when(configurations.lock(OWNER_USER_ID, DEEPLINK_ID)).thenReturn(Optional.empty());

    assertThrows(
        DomainException.class,
        () -> service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "public-hash", "CN"));

    verify(authAttempts, never()).replace(any(), any());
  }

  private static PluginCredentialRow credential(String payloadJson) {
    return credential(STATIC_ID, payloadJson);
  }

  private static PluginCredentialRow credential(String pluginId, String payloadJson) {
    return new PluginCredentialRow(
        OWNER_USER_ID,
        UUID.randomUUID(),
        pluginId,
        payloadJson,
        null,
        null,
        null,
        PluginCredentialStatus.CONNECTED,
        null,
        null,
        null,
        null,
        1L);
  }

  /** 以 endpoint 为认证目标的静态密钥 Plugin，记录 configure 看到的候选配置与凭据。 */
  private static final class StaticKeyPlugin implements Plugin {

    private PluginConfig lastConfig;
    private PluginCredentialSnapshot lastCandidate;
    private boolean reject;
    private Runnable onConfigure = () -> {};

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(STATIC_ID, "Static", "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return new PluginConfigSchema(
          new InputSchema(
              "config",
              Map.of(
                  "endpoint", new StringSchema("endpoint"),
                  "maxTokens", new IntegerSchema("maximum tokens"),
                  "temperature", new NumberSchema("sampling temperature"),
                  "weight", new NumberSchema("large exponent probe")),
              Set.of(),
              false),
          VALUES_A,
          Map.of("apiKey", "API key", "region", "Region"));
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.StaticKey("apiKey", Set.of("endpoint"));
    }

    @Override
    public Set<URI> outboundDestinations(PluginConfig config) {
      return Set.of(URI.create(JsonValues.readTree(config.valuesJson()).path("endpoint").asText()));
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      if (reject) {
        throw new IllegalArgumentException("rejected");
      }
      onConfigure.run();
      lastConfig = config;
      try {
        lastCandidate = context.credentialAccess().resolve();
      } catch (PluginCredentialUnavailableException notConnected) {
        lastCandidate = null;
      }
      return TestPluginFixtures.emptyInstance();
    }
  }

  private static final class DeepLinkPlugin implements Plugin {

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(DEEPLINK_ID, "DeepLink", "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.emptySchemaWithSecrets(Map.of("token", "token"));
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.DeepLink(List.of("CN"));
    }

    @Override
    public Optional<PluginAuthHandler> authHandler() {
      return Optional.of(mock(PluginAuthHandler.class));
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }
  }
}
