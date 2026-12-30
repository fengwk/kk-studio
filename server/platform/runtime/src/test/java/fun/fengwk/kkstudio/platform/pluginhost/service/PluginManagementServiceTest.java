package fun.fengwk.kkstudio.platform.pluginhost.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.platform.plugin.AuthProvider;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheck;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialAccess;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialKind;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** {@link PluginManagementService} 的安全投影、认证协议与连接检查。 */
class PluginManagementServiceTest {

  private static final String STATIC_ID = "static.plugin";
  private static final String DEEPLINK_ID = "deeplink.plugin";
  private static final String NONE_ID = "none.plugin";
  private static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");
  private static final Long OWNER_USER_ID = 701L;

  private final PluginConfigurationRepository configurations =
      mock(PluginConfigurationRepository.class);
  private final PluginCredentialRepository credentials = mock(PluginCredentialRepository.class);
  private final PluginConfigurationService configurationService =
      mock(PluginConfigurationService.class);
  private final PluginHttpClient httpClient = mock(PluginHttpClient.class);
  private final AuthProvider authHandler = mock(AuthProvider.class);
  private final PluginConnectionCheck connectionCheck = mock(PluginConnectionCheck.class);

  private Supplier<Set<URI>> destinations = Set::of;
  private PluginCatalogRuntime runtime;
  private PluginManagementService service;

  @BeforeEach
  void setUp() {
    PluginRegistry registry =
        new PluginRegistry(List.of(new StaticKeyPlugin(), new DeepLinkPlugin(), new NonePlugin()));
    stored(STATIC_ID, 2L);
    stored(DEEPLINK_ID, 1L);
    stored(NONE_ID, 1L);
    when(credentials.find(any(), anyString())).thenReturn(Optional.empty());
    runtime =
        new PluginCatalogRuntime(
            registry,
            configurations,
            (ownerUserId, plugin, config) ->
                new PluginContext(
                    mock(PluginCredentialAccess.class), mock(PluginResourceGateway.class)),
            8,
            Duration.ofMinutes(5),
            Clock.fixed(NOW, ZoneOffset.UTC));
    service =
        new PluginManagementService(
            registry,
            runtime,
            configurations,
            credentials,
            configurationService,
            httpClient,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @AfterEach
  void tearDown() {
    runtime.close();
  }

  /** 投影只暴露秘密是否已录入；desired 取自数据库、applied 取自本节点快照。 */
  @Test
  void projectsInstalledPluginsWithoutSecrets() {
    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(
            Optional.of(
                new PluginCredentialRow(
                    OWNER_USER_ID,
                    UUID.randomUUID(),
                    STATIC_ID,
                    "{\"apiKey\":\"secret-value\"}",
                    PluginCredentialKind.STATIC_KEY,
                    null,
                    null,
                    null,
                    PluginCredentialStatus.CONNECTED,
                    null,
                    null,
                    null,
                    null,
                    1L)));

    List<PluginDTO> plugins = service.listPlugins(OWNER_USER_ID);

    assertEquals(
        List.of(DEEPLINK_ID, NONE_ID, STATIC_ID),
        plugins.stream().map(PluginDTO::getPluginId).toList());
    PluginDTO staticPlugin = service.getPlugin(OWNER_USER_ID, STATIC_ID);
    assertEquals(new PluginAuthKindDTO.StaticKey("apiKey"), staticPlugin.getAuthKind());
    assertEquals(PluginCredentialStatus.CONNECTED, staticPlugin.getStatus());
    assertTrue(staticPlugin.getConfiguration().getSecrets().get("apiKey").isConfigured());
    assertFalse(staticPlugin.toString().contains("secret-value"));
    assertEquals(2L, staticPlugin.getConfiguration().getVersion());
    assertEquals("{}", staticPlugin.getConfiguration().getValuesJson());
    assertEquals(2L, staticPlugin.getAppliedVersion());
    assertNull(staticPlugin.getApplicationError());
    assertTrue(staticPlugin.isConnectionCheckSupported());
    assertEquals(List.of(), staticPlugin.getPluginToolNames());

    PluginDTO deepLink = service.getPlugin(OWNER_USER_ID, DEEPLINK_ID);
    assertEquals(
        new PluginAuthKindDTO.Interactive(List.of("CN", "US"), false), deepLink.getAuthKind());
    assertEquals(PluginCredentialStatus.NOT_CONNECTED, deepLink.getStatus());
    assertNull(service.getPlugin(OWNER_USER_ID, NONE_ID).getAuthKind());
    assertThrows(DomainException.class, () -> service.getPlugin(OWNER_USER_ID, "ghost"));
  }

  /** 列表为每个插件独立获取运行时快照，单个未应用项仍保留在列表中。 */
  @Test
  void acquiresRuntimePerPluginWhenListing() {
    PluginCatalogRuntime unavailableRuntime = mock(PluginCatalogRuntime.class);
    when(unavailableRuntime.acquire(OWNER_USER_ID, STATIC_ID))
        .thenThrow(DomainException.unavailable("PLUGIN_CACHE_BUSY", "cache capacity is busy"));
    when(unavailableRuntime.acquire(OWNER_USER_ID, DEEPLINK_ID))
        .thenThrow(DomainException.unavailable("PLUGIN_NOT_APPLIED", "not applied"));
    when(unavailableRuntime.acquire(OWNER_USER_ID, NONE_ID))
        .thenThrow(DomainException.unavailable("PLUGIN_NOT_APPLIED", "not applied"));
    PluginManagementService unavailableService =
        new PluginManagementService(
            new PluginRegistry(
                List.of(new StaticKeyPlugin(), new DeepLinkPlugin(), new NonePlugin())),
            unavailableRuntime,
            configurations,
            credentials,
            configurationService,
            httpClient,
            Clock.fixed(NOW, ZoneOffset.UTC));

    List<PluginDTO> plugins = unavailableService.listPlugins(OWNER_USER_ID);

    assertEquals(3, plugins.size());
    verify(unavailableRuntime).acquire(OWNER_USER_ID, STATIC_ID);
    verify(unavailableRuntime).acquire(OWNER_USER_ID, DEEPLINK_ID);
    verify(unavailableRuntime).acquire(OWNER_USER_ID, NONE_ID);
  }

  /** 缺少用户配置行时投影 schema 默认值与首个修订，且不要求先持久化。 */
  @Test
  void synthesizesFirstRevisionFromDefaultsWhenNoConfigurationExists() {
    when(configurations.find(OWNER_USER_ID, STATIC_ID)).thenReturn(Optional.empty());
    PluginCatalogRuntime unavailableRuntime = mock(PluginCatalogRuntime.class);
    when(unavailableRuntime.acquire(OWNER_USER_ID, STATIC_ID))
        .thenThrow(DomainException.unavailable("PLUGIN_NOT_APPLIED", "not applied"));
    PluginManagementService defaultsService =
        new PluginManagementService(
            new PluginRegistry(List.of(new StaticKeyPlugin())),
            unavailableRuntime,
            configurations,
            credentials,
            configurationService,
            httpClient,
            Clock.fixed(NOW, ZoneOffset.UTC));

    PluginDTO dto = defaultsService.getPlugin(OWNER_USER_ID, STATIC_ID);

    assertEquals(1L, dto.getConfiguration().getVersion());
    assertEquals("{}", dto.getConfiguration().getValuesJson());
    assertNull(dto.getAppliedVersion());
  }

  /** 管理面投影逐字转发数据库中的 valuesJson，不重新解析或序列化数字。 */
  @Test
  void projectsStoredValuesJsonVerbatim() {
    String exact =
        "{\"maxTokens\":9007199254740993123456789,"
            + "\"temperature\":1.230000,"
            + "\"weight\":1E+1000}";
    when(configurations.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(new PluginConfigurationRow(STATIC_ID, 2L, exact)));

    PluginDTO dto = service.getPlugin(OWNER_USER_ID, STATIC_ID);

    assertEquals(exact, dto.getConfiguration().getValuesJson());
    assertTrue(dto.getConfiguration().getValuesJson().contains("9007199254740993123456789"));
    assertTrue(dto.getConfiguration().getValuesJson().contains("1.230000"));
    assertTrue(dto.getConfiguration().getValuesJson().contains("1E+1000"));
  }

  @Test
  void projectsNewConfigurationWhenRevisionAdvancesBeforeAcquire() {
    when(configurations.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(Optional.of(new PluginConfigurationRow(STATIC_ID, 2L, "{}")))
        .thenReturn(Optional.of(new PluginConfigurationRow(STATIC_ID, 3L, "{ }")));

    PluginDTO dto = service.getPlugin(OWNER_USER_ID, STATIC_ID);

    assertEquals(3L, dto.getAppliedVersion());
    assertEquals(3L, dto.getConfiguration().getVersion());
    assertEquals("{ }", dto.getConfiguration().getValuesJson());
    assertNull(dto.getApplicationError());
  }

  /** 运行快照获取不可用时仍返回所有者已保存的安全配置投影。 */
  @Test
  void reportsPendingApplicationWithoutHidingConfiguredProperties() {
    when(credentials.find(OWNER_USER_ID, STATIC_ID))
        .thenReturn(
            Optional.of(
                new PluginCredentialRow(
                    OWNER_USER_ID,
                    UUID.randomUUID(),
                    STATIC_ID,
                    "{\"region\":\"eu\"}",
                    PluginCredentialKind.STATIC_KEY,
                    null,
                    null,
                    null,
                    PluginCredentialStatus.CONNECTED,
                    null,
                    null,
                    null,
                    null,
                    1L)));
    stored(STATIC_ID, 3L);
    PluginCatalogRuntime unavailableRuntime = mock(PluginCatalogRuntime.class);
    when(unavailableRuntime.acquire(OWNER_USER_ID, STATIC_ID))
        .thenThrow(
            DomainException.unavailable("PLUGIN_NOT_APPLIED", "plugin configuration not applied"));
    PluginManagementService unavailableService =
        new PluginManagementService(
            new PluginRegistry(List.of(new StaticKeyPlugin())),
            unavailableRuntime,
            configurations,
            credentials,
            configurationService,
            httpClient,
            Clock.fixed(NOW, ZoneOffset.UTC));

    PluginDTO dto =
        unavailableService.updateConfiguration(OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of(), false);

    verify(configurationService).configure(OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of(), false);
    assertEquals(PluginCredentialStatus.NOT_CONNECTED, dto.getStatus());
    assertEquals(3L, dto.getConfiguration().getVersion());
    assertNull(dto.getAppliedVersion());
    assertEquals("{}", dto.getConfiguration().getValuesJson());
    assertTrue(dto.getConfiguration().getSecrets().containsKey("apiKey"));
    assertFalse(dto.toString().contains("eu"));
    assertEquals(PluginManagementService.PENDING_APPLICATION_ERROR, dto.getApplicationError());
    verify(unavailableRuntime).acquire(OWNER_USER_ID, STATIC_ID);
  }

  /** 除已知的未应用状态外，运行时诊断错误必须原样传播。 */
  @Test
  void doesNotHideUnrelatedRuntimeFailures() {
    stored(STATIC_ID, 2L);
    PluginCatalogRuntime brokenRuntime = mock(PluginCatalogRuntime.class);
    IllegalStateException diagnostic = new IllegalStateException("unexpected diagnostic");
    when(brokenRuntime.acquire(OWNER_USER_ID, STATIC_ID)).thenThrow(diagnostic);
    PluginManagementService brokenService =
        new PluginManagementService(
            new PluginRegistry(List.of(new StaticKeyPlugin())),
            brokenRuntime,
            configurations,
            credentials,
            configurationService,
            httpClient,
            Clock.fixed(NOW, ZoneOffset.UTC));

    IllegalStateException error =
        assertThrows(
            IllegalStateException.class, () -> brokenService.getPlugin(OWNER_USER_ID, STATIC_ID));

    assertSame(diagnostic, error);
  }

  /** 有效补丁原样传给配置服务，非规范字段名与缺失操作被拒绝且错误不泄露秘密。 */
  @Test
  void validatesSecretPatchFieldNamesBeforeSaving() {
    String secret = "sensitive-patch-marker";
    service.updateConfiguration(
        OWNER_USER_ID,
        STATIC_ID,
        2L,
        "{}",
        Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, secret)),
        false);
    verify(configurationService)
        .configure(
            OWNER_USER_ID,
            STATIC_ID,
            2L,
            "{}",
            Map.of("apiKey", new SecretUpdate(SecretUpdate.Operation.SET, secret)),
            false);
    service.updateConfiguration(
        OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of("apiKey", SecretUpdate.keep()), false);
    verify(configurationService)
        .configure(
            OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of("apiKey", SecretUpdate.keep()), false);
    service.updateConfiguration(
        OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of("apiKey", SecretUpdate.clear()), false);
    verify(configurationService)
        .configure(
            OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of("apiKey", SecretUpdate.clear()), false);

    Map<String, SecretUpdate> nullEntry = new HashMap<>();
    nullEntry.put("apiKey", null);
    for (Map<String, SecretUpdate> invalid :
        List.of(nullEntry, Map.of(" apiKey", SecretUpdate.keep()))) {
      DomainException error =
          assertThrows(
              DomainException.class,
              () ->
                  service.updateConfiguration(OWNER_USER_ID, STATIC_ID, 2L, "{}", invalid, false));
      assertFalse(error.toString().contains(secret));
    }
  }

  /** 保存前检查插件声明的出站目标；策略拒绝时只返回安全诊断，不进入写入口。 */
  @Test
  void rejectsDisallowedDestinationBeforeSaving() throws Exception {
    URI destination = URI.create("https://a.example");
    destinations = () -> Set.of(destination);
    DestinationException blocked = new DestinationException("destination blocked");
    blocked.addSuppressed(new IllegalStateException(destination.toString()));
    doThrow(blocked).when(httpClient).validate(destination);

    DomainException failure =
        assertThrows(
            DomainException.class,
            () -> service.updateConfiguration(OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of(), false));

    assertEquals(DomainErrorCode.VALIDATION, failure.code());
    assertEquals(
        "static.plugin destination rejected by outbound policy: destination blocked",
        failure.getMessage());
    assertNull(failure.getCause());
    verifyNoInteractions(configurationService);
  }

  /** 与 schema 不符的普通值、插件拒绝的目标字段都在检查目标之前拒绝，错误不回显提交内容。 */
  @Test
  void rejectsInvalidValuesBeforeCheckingDestinations() {
    DomainException mismatch =
        assertThrows(
            DomainException.class,
            () ->
                service.updateConfiguration(
                    OWNER_USER_ID, STATIC_ID, 2L, "{\"unknown\":\"marker\"}", Map.of(), false));
    assertEquals("valuesJson must match the plugin schema", mismatch.getMessage());

    destinations =
        () -> {
          throw new IllegalArgumentException("destination field is invalid");
        };
    DomainException rejected =
        assertThrows(
            DomainException.class,
            () -> service.updateConfiguration(OWNER_USER_ID, STATIC_ID, 2L, "{}", Map.of(), false));
    assertEquals("plugin rejected the configuration", rejected.getMessage());
    assertEquals(DomainErrorCode.VALIDATION, rejected.code());
    verifyNoInteractions(httpClient, configurationService);
  }

  /** prepare 校验插件登录信息，并将公开句柄摘要交给配置写入口持久化。 */
  @Test
  void prepareAuthDelegatesHashedAttempt() {
    when(authHandler.startLogin("CN", null, null)).thenReturn("https://login.example/cn");

    PluginAuthPrepareDTO prepared = service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "CN");

    assertEquals("https://login.example/cn", prepared.getLoginUrl());
    verify(configurationService)
        .prepareAuth(
            OWNER_USER_ID,
            DEEPLINK_ID,
            PluginAuthNonce.hash(prepared.getAuthAttemptId()),
            "CN",
            null,
            null);
  }

  /** 非交互 Plugin、未声明 region、插件拒绝 region 或不给登录地址都拒绝 prepare。 */
  @Test
  void prepareAuthRejectsInvalidRequests() {
    assertThrows(DomainException.class, () -> service.prepareAuth(OWNER_USER_ID, STATIC_ID, "CN"));
    assertThrows(
        DomainException.class, () -> service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "EU"));
    when(authHandler.startLogin("CN", null, null)).thenThrow(new IllegalStateException("no"));
    assertThrows(
        DomainException.class, () -> service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "CN"));
    when(authHandler.startLogin("US", null, null)).thenReturn(" ");
    assertThrows(
        DomainException.class, () -> service.prepareAuth(OWNER_USER_ID, DEEPLINK_ID, "US"));
    verify(configurationService, never())
        .prepareAuth(any(), anyString(), anyString(), anyString(), any(), any());
  }

  /** complete 认领 attempt，并把同 region、时限可用的材料与认领交给配置写入口。 */
  @Test
  void completeAuthWritesTheMaterial() {
    String handle = PluginAuthNonce.issue();
    PluginAuthAttemptRow pending = stubPending(handle);
    PluginAuthAttemptRow claim = claim(pending);
    when(configurationService.claimAuth(pending)).thenReturn(Optional.of(claim));
    PluginCredentialMaterial material = material("CN", NOW.plusSeconds(3600));
    when(authHandler.completeLogin("CN", "app://callback", null)).thenReturn(material);

    service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, "app://callback");

    verify(configurationService).completeAuth(claim, material);
  }

  @Test
  void completeRejectsInvalidInputBeforeClaim() {
    assertThrows(
        DomainException.class,
        () -> service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, "bad", "app://cb"));
    String handle = PluginAuthNonce.issue();
    assertEquals(
        PluginAuthStatus.INACTIVE,
        service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, "app://cb"));
    stubPending(handle);
    assertThrows(
        DomainException.class, () -> service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, " "));
    when(authHandler.validateCallback("CN", "app://cb")).thenThrow(new IllegalArgumentException());
    assertThrows(
        DomainException.class,
        () -> service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, "app://cb"));
    verify(configurationService, never()).claimAuth(any());
  }

  @Test
  void completeDoesNotWriteUnusableOrUnobservedCredential() {
    String handle = PluginAuthNonce.issue();
    PluginAuthAttemptRow pending = stubPending(handle);
    PluginAuthAttemptRow claim = claim(pending);
    when(configurationService.claimAuth(pending)).thenReturn(Optional.of(claim));
    when(authHandler.completeLogin("CN", "app://lost", null))
        .thenThrow(new IllegalStateException());
    service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, "app://lost");
    for (PluginCredentialMaterial material :
        List.of(
            material("US", NOW.plusSeconds(3600)),
            material("CN", NOW),
            new PluginCredentialMaterial(
                PluginCredentialKind.INTERACTIVE,
                "CN",
                NOW.plusSeconds(3600),
                NOW.minusSeconds(30),
                "{}"))) {
      when(authHandler.completeLogin("CN", "app://other", null)).thenReturn(material);
      service.completeAuth(OWNER_USER_ID, DEEPLINK_ID, handle, "app://other");
    }
    verify(configurationService, times(4))
        .finishUnsuccessfulAuth(claim, PluginAuthStatus.UNCERTAIN);
    verify(configurationService, never()).completeAuth(any(), any());
  }

  private PluginAuthAttemptRow stubPending(String handle) {
    String hash = PluginAuthNonce.hash(handle);
    var row =
        new PluginAuthAttemptRow(
            OWNER_USER_ID, DEEPLINK_ID, hash, null, 1L, "CN", null, null, null);
    when(configurationService.findAuth(OWNER_USER_ID, DEEPLINK_ID, hash))
        .thenReturn(Optional.of(row));
    return row;
  }

  @Test
  void disconnectDelegatesToTheWriteEntry() {
    service.disconnect(OWNER_USER_ID, DEEPLINK_ID);

    verify(configurationService).disconnect(OWNER_USER_ID, DEEPLINK_ID);
  }

  /** 连接检查要求请求修订等于已应用修订，插件未声明能力时拒绝。 */
  @Test
  void checkConnectionRunsAgainstTheAppliedInstance() {
    when(connectionCheck.check())
        .thenReturn(
            new PluginConnectionCheckResult(
                PluginConnectionCheckResult.Reachability.REACHABLE,
                PluginConnectionCheckResult.Authentication.ACCEPTED));

    PluginConnectionCheckDTO result = service.checkConnection(OWNER_USER_ID, STATIC_ID, 2L);

    assertEquals(2L, result.getAppliedVersion());
    assertEquals(NOW, result.getCheckedAt());
    assertEquals(PluginConnectionCheckDTO.Reachability.REACHABLE, result.getReachability());
    assertThrows(
        DomainException.class, () -> service.checkConnection(OWNER_USER_ID, STATIC_ID, 1L));
    assertThrows(DomainException.class, () -> service.checkConnection(OWNER_USER_ID, NONE_ID, 1L));
  }

  /** 已安装但尚未进入本节点应用快照的 Plugin 报稳定 unavailable reason，而不是泄漏 NoSuchElementException。 */
  @Test
  void checkConnectionReportsPluginThatCouldNotBeAppliedOnThisNode() {
    PluginRegistry installed = new PluginRegistry(List.of(new StaticKeyPlugin()));
    PluginRegistry failingRuntimePlugin =
        new PluginRegistry(
            List.of(
                new BasePlugin(STATIC_ID) {
                  @Override
                  public PluginAuthSpec authenticationSpec() {
                    return new PluginAuthSpec.None();
                  }

                  @Override
                  public PluginInstance configure(PluginConfig config, PluginContext context) {
                    throw new IllegalStateException("untrusted plugin diagnostic");
                  }
                }));
    PluginCatalogRuntime notApplied =
        new PluginCatalogRuntime(
            failingRuntimePlugin,
            configurations,
            (ownerUserId, plugin, config) ->
                new PluginContext(
                    mock(PluginCredentialAccess.class), mock(PluginResourceGateway.class)),
            8,
            Duration.ofMinutes(5),
            Clock.fixed(NOW, ZoneOffset.UTC));
    try {
      PluginManagementService notAppliedService =
          new PluginManagementService(
              installed,
              notApplied,
              configurations,
              credentials,
              configurationService,
              httpClient,
              Clock.fixed(NOW, ZoneOffset.UTC));

      DomainException error =
          assertThrows(
              DomainException.class,
              () -> notAppliedService.checkConnection(OWNER_USER_ID, STATIC_ID, 2L));

      assertEquals(DomainErrorCode.UNAVAILABLE, error.code());
      assertEquals("PLUGIN_NOT_APPLIED", error.reason());
    } finally {
      notApplied.close();
    }
  }

  private void stored(String pluginId, long revision) {
    when(configurations.find(OWNER_USER_ID, pluginId))
        .thenReturn(Optional.of(new PluginConfigurationRow(pluginId, revision, "{}")));
    when(configurations.findAll(OWNER_USER_ID))
        .thenReturn(
            List.of(
                new PluginConfigurationRow(STATIC_ID, 2L, "{}"),
                new PluginConfigurationRow(DEEPLINK_ID, 1L, "{}"),
                new PluginConfigurationRow(NONE_ID, 1L, "{}")));
  }

  private static PluginAuthAttemptRow claim(PluginAuthAttemptRow pending) {
    return new PluginAuthAttemptRow(
        OWNER_USER_ID,
        DEEPLINK_ID,
        pending.nonceHash(),
        "claim-hash",
        1L,
        pending.region(),
        null,
        null,
        null);
  }

  private static PluginCredentialMaterial material(String region, Instant expiresAt) {
    return new PluginCredentialMaterial(
        PluginCredentialKind.INTERACTIVE, region, expiresAt, NOW, "{\"token\":\"t\"}");
  }

  private abstract static class BasePlugin implements Plugin {

    private final String pluginId;

    BasePlugin(String pluginId) {
      this.pluginId = pluginId;
    }

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(pluginId, pluginId, "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.EMPTY_SCHEMA;
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }
  }

  private final class StaticKeyPlugin extends BasePlugin {

    StaticKeyPlugin() {
      super(STATIC_ID);
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return TestPluginFixtures.emptySchemaWithSecrets(
          Map.of("apiKey", "API key", "region", "Region"));
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.StaticKey("apiKey", Set.of());
    }

    @Override
    public Set<URI> outboundDestinations(PluginConfig config) {
      return destinations.get();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return new PluginInstance() {
        @Override
        public Optional<PluginConnectionCheck> connectionCheck() {
          return Optional.of(connectionCheck);
        }

        @Override
        public void close() {}
      };
    }
  }

  private final class DeepLinkPlugin extends BasePlugin {

    DeepLinkPlugin() {
      super(DEEPLINK_ID);
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.Interactive(List.of("CN", "US"), authHandler);
    }
  }

  private static final class NonePlugin extends BasePlugin {

    NonePlugin() {
      super(NONE_ID);
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }
  }
}
