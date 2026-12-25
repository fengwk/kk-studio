package fun.fengwk.kkstudio.platform.pluginhost.service;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthHandler;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheck;
import fun.fengwk.kkstudio.platform.plugin.PluginConnectionCheckResult;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialProjection;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialStatus;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginFunctionNamesProjection;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.Authentication;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.BrowserSession;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.Reachability;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginSecretProjectionDTO;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Plugin 管理面用例：安全投影、保存配置、{@code DEEP_LINK} 认证的 prepare / complete / disconnect 与显式连接检查。
 *
 * <p>只路由到已安装 Plugin。交互式认证先一次性认领 attempt，再在事务外校验回调；仅仍有效的认领可以写入同 region 的凭据。回调地址既不落库也不进日志或异常消息。
 */
@Slf4j
public final class PluginManagementService {

  /** 已保存但本节点尚未应用时的固定说明。 */
  public static final String PENDING_APPLICATION_ERROR =
      "configuration is saved but this node has not applied it yet";

  private static final String RESOURCE = "plugin";
  private static final SchemaJsonCodec SCHEMA_CODEC = new SchemaJsonCodec();

  private final PluginRegistry registry;
  private final Supplier<PluginCatalogRuntime> catalogRuntime;
  private final PluginConfigurationRepository configurations;
  private final PluginCredentialRepository credentials;
  private final PluginConfigurationService configurationService;
  private final PluginHttpClient httpClient;
  private final PluginFunctionNamesProjection functionNamesProjection;
  private final Clock clock;

  public PluginManagementService(
      PluginRegistry registry,
      Supplier<PluginCatalogRuntime> catalogRuntime,
      PluginConfigurationRepository configurations,
      PluginCredentialRepository credentials,
      PluginConfigurationService configurationService,
      PluginHttpClient httpClient,
      PluginFunctionNamesProjection functionNamesProjection,
      Clock clock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.catalogRuntime = Objects.requireNonNull(catalogRuntime, "catalogRuntime");
    this.configurations = Objects.requireNonNull(configurations, "configurations");
    this.credentials = Objects.requireNonNull(credentials, "credentials");
    this.configurationService =
        Objects.requireNonNull(configurationService, "configurationService");
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    this.functionNamesProjection =
        Objects.requireNonNull(functionNamesProjection, "functionNamesProjection");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** 已安装 Plugin 的安全投影；每个插件独立租用其所有者的当前快照。 */
  public List<PluginDTO> listPlugins(UUID ownerUserId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    return registry.plugins().stream().map(plugin -> describe(ownerUserId, plugin)).toList();
  }

  public PluginDTO getPlugin(UUID ownerUserId, String pluginId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    return describe(ownerUserId, requirePlugin(pluginId));
  }

  public PluginDTO updateConfiguration(
      UUID ownerUserId,
      String pluginId,
      long expectedVersion,
      String valuesJson,
      Map<String, SecretUpdate> secretPatch,
      boolean confirmCredentialReset) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    Map<String, SecretUpdate> patch = canonicalPatch(secretPatch);
    requireAllowedDestinations(plugin, expectedVersion, valuesJson);
    configurationService.configure(
        ownerUserId, pluginId, expectedVersion, valuesJson, patch, confirmCredentialReset);
    return describe(ownerUserId, plugin);
  }

  /** 检查插件声明的出站目标。解析域名可能很慢，因此在保存事务之外完成；每次实际请求仍会重新检查。 */
  private void requireAllowedDestinations(Plugin plugin, long expectedVersion, String valuesJson) {
    String values = PluginConfigurationService.resolveValues(plugin, valuesJson);
    Set<URI> destinations;
    try {
      destinations = plugin.outboundDestinations(new PluginConfig(expectedVersion, values));
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, "plugin rejected the configuration");
    }
    for (URI destination : destinations) {
      try {
        httpClient.validate(destination);
      } catch (DestinationException error) {
        throw DomainException.validation(
            RESOURCE,
            plugin.descriptor().name()
                + " destination rejected by outbound policy: "
                + error.getMessage());
      }
    }
  }

  /** 秘密补丁的字段名必须是规范的已声明字段名；操作与值由 {@link SecretUpdate} 自身约束，错误不得包含秘密值。 */
  private static Map<String, SecretUpdate> canonicalPatch(Map<String, SecretUpdate> secretPatch) {
    if (secretPatch == null) {
      return Map.of();
    }
    Map<String, SecretUpdate> patch = new LinkedHashMap<>();
    for (Map.Entry<String, SecretUpdate> entry : secretPatch.entrySet()) {
      String field = entry.getKey();
      if (field.isBlank() || !field.equals(field.strip())) {
        throw DomainException.validation(RESOURCE, "secretPatch must use canonical field names");
      }
      if (entry.getValue() == null) {
        throw DomainException.validation(RESOURCE, "secretPatch must declare an operation");
      }
      patch.put(field, entry.getValue());
    }
    return patch;
  }

  /** 校验 region、取官方登录地址，再写入本次唯一的 pending attempt。返回值只有 attemptId 与登录地址。 */
  public PluginAuthPrepareDTO prepareAuth(UUID ownerUserId, String pluginId, String region) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    PluginAuthSpec.DeepLink deepLink = requireDeepLink(plugin);
    PluginAuthHandler handler = requireAuthHandler(plugin);
    if (!deepLink.acceptsRegion(region)) {
      throw DomainException.validation(RESOURCE, "region must be one of the declared candidates");
    }
    String loginUrl;
    try {
      loginUrl = handler.loginUrl(region);
    } catch (RuntimeException error) {
      log.debug(
          "Plugin {} rejected the selected region: {}", pluginId, error.getClass().getSimpleName());
      throw DomainException.validation(RESOURCE, "plugin rejected the selected region");
    }
    if (loginUrl == null || loginUrl.isBlank()) {
      throw DomainException.validation(RESOURCE, "plugin did not provide a login url");
    }
    String authAttemptId = PluginAuthNonce.issue();
    configurationService.prepareAuth(
        ownerUserId, pluginId, PluginAuthNonce.hash(authAttemptId), region);
    PluginAuthPrepareDTO response = new PluginAuthPrepareDTO();
    response.setAuthAttemptId(authAttemptId);
    response.setLoginUrl(loginUrl);
    return response;
  }

  /** 认领 attempt、在配置锁外调用 Plugin，再以认领所有权写入凭据。 */
  public PluginDTO completeAuth(
      UUID ownerUserId, String pluginId, String authAttemptId, String callbackUrl) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    PluginAuthSpec.DeepLink deepLink = requireDeepLink(plugin);
    PluginAuthHandler handler = requireAuthHandler(plugin);
    if (!PluginAuthNonce.isValidHandle(authAttemptId)) {
      throw DomainException.validation(
          RESOURCE, "authAttemptId must be a canonical attempt handle");
    }
    if (callbackUrl == null || callbackUrl.isBlank()) {
      throw DomainException.validation(RESOURCE, "callbackUrl must not be blank");
    }
    PluginAuthAttemptRow attempt =
        configurationService.claimAuth(ownerUserId, pluginId, PluginAuthNonce.hash(authAttemptId));
    Instant now = clock.instant();
    PluginCredentialMaterial material;
    try {
      material = handler.complete(callbackUrl);
    } catch (RuntimeException error) {
      log.debug(
          "Plugin {} rejected the auth callback: {}", pluginId, error.getClass().getSimpleName());
      throw DomainException.validation(RESOURCE, "plugin rejected the auth callback");
    }
    if (material == null
        || !material.interactive()
        || !attempt.region().equals(material.region())
        || !deepLink.acceptsRegion(material.region())) {
      throw DomainException.validation(
          RESOURCE, "plugin returned a credential outside the prepared region");
    }
    if (!material.expiresAt().isAfter(now) || material.nextRefreshAt().isBefore(now)) {
      throw DomainException.validation(RESOURCE, "plugin returned an unusable credential lifetime");
    }
    configurationService.completeAuth(attempt, material);
    return describe(ownerUserId, plugin);
  }

  public void disconnect(UUID ownerUserId, String pluginId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    configurationService.disconnect(ownerUserId, pluginId);
  }

  /** 对本节点当前实例执行一次显式只读连接检查；请求版本必须等于本节点已应用的版本。 */
  public PluginConnectionCheckDTO checkConnection(
      UUID ownerUserId, String pluginId, long expectedVersion) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    requirePlugin(pluginId);
    try (PluginCatalogRuntime.Lease lease = catalogRuntime.get().acquire(ownerUserId, pluginId)) {
      PluginCatalogSnapshot.ConfiguredPlugin configured =
          applied(lease.snapshot(), pluginId)
              .orElseThrow(
                  () ->
                      DomainException.unavailable("PLUGIN_NOT_APPLIED", PENDING_APPLICATION_ERROR));
      long appliedVersion = configured.config().revision();
      if (expectedVersion != appliedVersion) {
        throw DomainException.versionConflict(RESOURCE, expectedVersion, appliedVersion);
      }
      PluginConnectionCheck connectionCheck =
          configured
              .instance()
              .connectionCheck()
              .orElseThrow(
                  () ->
                      DomainException.validation(
                          RESOURCE, "plugin does not support connection checks"));
      PluginConnectionCheckResult result = connectionCheck.check();
      PluginConnectionCheckDTO dto = new PluginConnectionCheckDTO();
      dto.setPluginId(pluginId);
      dto.setAppliedVersion(appliedVersion);
      dto.setCheckedAt(clock.instant());
      dto.setReachability(Reachability.valueOf(result.reachability().name()));
      dto.setAuthentication(Authentication.valueOf(result.authentication().name()));
      dto.setBrowserSession(BrowserSession.valueOf(result.browserSession().name()));
      return dto;
    }
  }

  private PluginDTO describe(UUID ownerUserId, Plugin plugin) {
    String pluginId = plugin.descriptor().pluginId();
    PluginConfigurationRow desired = configuration(ownerUserId, plugin);
    PluginCatalogRuntime runtime = catalogRuntime.get();
    PluginCatalogRuntime.Lease lease;
    try {
      lease = runtime.acquire(ownerUserId, pluginId);
    } catch (DomainException error) {
      if (error.code() != DomainErrorCode.UNAVAILABLE
          || (!"PLUGIN_NOT_APPLIED".equals(error.reason())
              && !"PLUGIN_CACHE_BUSY".equals(error.reason()))) {
        throw error;
      }
      return describe(ownerUserId, plugin, desired, null);
    }
    try (lease) {
      return describe(ownerUserId, plugin, desired, lease.snapshot());
    }
  }

  /** 安全投影：配置取自所有者的数据库当前行，能力与已应用版本取自其运行快照；秘密只以说明与布尔出现。 */
  private PluginDTO describe(
      UUID ownerUserId,
      Plugin plugin,
      PluginConfigurationRow desired,
      PluginCatalogSnapshot snapshot) {
    PluginDescriptor descriptor = plugin.descriptor();
    String pluginId = descriptor.pluginId();
    Optional<PluginCredentialRow> credential = credentials.find(ownerUserId, pluginId);
    Set<String> configuredSecrets =
        configuredSecretFields(plugin, credential.map(PluginCredentialRow::payloadJson));
    PluginDTO dto = new PluginDTO();
    dto.setPluginId(pluginId);
    dto.setName(descriptor.name());
    dto.setPluginVersion(descriptor.version());
    PluginAuthKindDTO authKind = authKindOf(plugin.authenticationSpec());
    dto.setAuthKind(authKind);
    if (authKind != null) {
      Instant now = clock.instant();
      PluginCredentialProjection projection =
          credential
              .map(row -> row.projection(now))
              .orElseGet(PluginCredentialProjection::notConnected);
      boolean staticKeyMissing =
          plugin.authenticationSpec() instanceof PluginAuthSpec.StaticKey staticKey
              && !configuredSecrets.contains(staticKey.secretField());
      dto.setStatus(staticKeyMissing ? PluginCredentialStatus.NOT_CONNECTED : projection.status());
      dto.setRegion(projection.region());
      dto.setExpiresAt(projection.expiresAt());
      dto.setNextRefreshAt(projection.nextRefreshAt());
      dto.setLastRefreshedAt(projection.lastRefreshedAt());
      dto.setLastRefreshError(projection.lastRefreshError());
    }
    dto.setConfiguration(configurationOf(plugin, desired, configuredSecrets));
    Optional<PluginCatalogSnapshot.ConfiguredPlugin> applied =
        snapshot != null ? applied(snapshot, pluginId) : Optional.empty();
    long appliedVersion = applied.map(entry -> entry.config().revision()).orElse(0L);
    dto.setAppliedVersion(applied.isPresent() ? appliedVersion : null);
    dto.setApplicationError(appliedVersion == desired.version() ? null : PENDING_APPLICATION_ERROR);
    dto.setConnectionCheckSupported(
        applied.flatMap(entry -> entry.instance().connectionCheck()).isPresent());
    dto.setPluginToolNames(
        snapshot == null
            ? List.of()
            : snapshot.pluginTools(pluginId).stream()
                .map(PluginTool::definition)
                .map(PluginTool.Definition::name)
                .toList());
    dto.setCanvasFunctionNames(
        snapshot != null
            ? applied
                .map(entry -> functionNamesProjection.functionNames(snapshot, entry))
                .orElse(List.of())
            : List.of());
    return dto;
  }

  private static PluginConfigurationDTO configurationOf(
      Plugin plugin, PluginConfigurationRow desired, Set<String> configuredSecrets) {
    PluginConfigSchema schema = plugin.configurationSchema();
    PluginConfigurationDTO configuration = new PluginConfigurationDTO();
    configuration.setVersion(desired.version());
    configuration.setValuesJson(desired.valuesJson());
    configuration.setValuesSchema(JsonValues.readTree(SCHEMA_CODEC.encode(schema.valuesSchema())));
    configuration.setDefaults(JsonValues.readTree(schema.defaultsJson()));
    Map<String, PluginSecretProjectionDTO> secrets = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : schema.secrets().entrySet()) {
      PluginSecretProjectionDTO secret = new PluginSecretProjectionDTO();
      secret.setDescription(entry.getValue());
      secret.setConfigured(configuredSecrets.contains(entry.getKey()));
      secrets.put(entry.getKey(), secret);
    }
    configuration.setSecrets(secrets);
    configuration.setCredentialContextFields(
        plugin.authenticationSpec().contextFields().stream().sorted().toList());
    return configuration;
  }

  /** 已录入的声明秘密字段名；只有字段名，绝无值。 */
  private static Set<String> configuredSecretFields(Plugin plugin, Optional<String> payload) {
    if (payload.isEmpty()) {
      return Set.of();
    }
    JsonNode node = JsonValues.readTree(payload.get());
    return plugin.configurationSchema().secrets().keySet().stream()
        .filter(node::has)
        .collect(Collectors.toUnmodifiableSet());
  }

  private static Optional<PluginCatalogSnapshot.ConfiguredPlugin> applied(
      PluginCatalogSnapshot snapshot, String pluginId) {
    return snapshot.configuredPlugins().stream()
        .filter(entry -> entry.descriptor().pluginId().equals(pluginId))
        .findFirst();
  }

  private PluginConfigurationRow configuration(UUID ownerUserId, Plugin plugin) {
    PluginDescriptor descriptor = plugin.descriptor();
    String pluginId = descriptor.pluginId();
    return configurations
        .find(ownerUserId, pluginId)
        .orElseGet(
            () ->
                new PluginConfigurationRow(
                    ownerUserId, pluginId, 1L, plugin.configurationSchema().defaultsJson()));
  }

  private Plugin requirePlugin(String pluginId) {
    return registry.find(pluginId).orElseThrow(() -> DomainException.notFound(RESOURCE));
  }

  private static PluginAuthHandler requireAuthHandler(Plugin plugin) {
    return plugin
        .authHandler()
        .orElseThrow(
            () ->
                DomainException.validation(
                    RESOURCE, "plugin does not provide interactive authentication"));
  }

  private static PluginAuthSpec.DeepLink requireDeepLink(Plugin plugin) {
    if (plugin.authenticationSpec() instanceof PluginAuthSpec.DeepLink deepLink) {
      return deepLink;
    }
    throw DomainException.validation(
        RESOURCE, "plugin does not provide interactive authentication");
  }

  private static PluginAuthKindDTO authKindOf(PluginAuthSpec authSpec) {
    return switch (authSpec) {
      case PluginAuthSpec.DeepLink deepLink -> new PluginAuthKindDTO.DeepLink(deepLink.regions());
      case PluginAuthSpec.StaticKey staticKey -> new PluginAuthKindDTO.StaticKey(
          staticKey.secretField());
      case PluginAuthSpec.None ignored -> null;
    };
  }
}
