package fun.fengwk.kkstudio.platform.pluginhost.service;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.hash.Sha256;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.schema.SchemaJsonCodec;
import fun.fengwk.kkstudio.platform.plugin.AuthProvider;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthRejectedException;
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
import fun.fengwk.kkstudio.platform.plugin.PluginRenewalNotSentException;
import fun.fengwk.kkstudio.platform.plugin.PluginTool;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogSnapshot;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthKindDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthPrepareDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginAuthStatus;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConfigurationDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO;
import fun.fengwk.kkstudio.platform.pluginhost.dto.PluginConnectionCheckDTO.Authentication;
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
import java.util.stream.Collectors;

/**
 * Plugin 管理面用例：安全投影、保存配置、{@code INTERACTIVE} 认证的 prepare / complete / disconnect 与显式连接检查。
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
  private final PluginCatalogRuntime catalogRuntime;
  private final PluginConfigurationRepository configurations;
  private final PluginCredentialRepository credentials;
  private final PluginConfigurationService configurationService;
  private final PluginHttpClient httpClient;
  private final Clock clock;

  public PluginManagementService(
      PluginRegistry registry,
      PluginCatalogRuntime catalogRuntime,
      PluginConfigurationRepository configurations,
      PluginCredentialRepository credentials,
      PluginConfigurationService configurationService,
      PluginHttpClient httpClient,
      Clock clock) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.catalogRuntime = Objects.requireNonNull(catalogRuntime, "catalogRuntime");
    this.configurations = Objects.requireNonNull(configurations, "configurations");
    this.credentials = Objects.requireNonNull(credentials, "credentials");
    this.configurationService =
        Objects.requireNonNull(configurationService, "configurationService");
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** 已安装 Plugin 的安全投影；每个插件独立租用其所有者的当前快照。 */
  public List<PluginDTO> listPlugins(Long ownerUserId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    return registry.plugins().stream().map(plugin -> describe(ownerUserId, plugin)).toList();
  }

  public PluginDTO getPlugin(Long ownerUserId, String pluginId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    return describe(ownerUserId, requirePlugin(pluginId));
  }

  public PluginDTO updateConfiguration(
      Long ownerUserId,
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

  public PluginAuthPrepareDTO prepareAuth(Long ownerUserId, String pluginId, String region) {
    PluginAuthSpec.Interactive spec = requireInteractive(requirePlugin(pluginId));
    if (!spec.acceptsRegion(region)) {
      throw DomainException.validation(RESOURCE, "region must match the declared candidates");
    }
    AuthProvider provider = spec.provider();
    URI target = callbackTarget(pluginId, provider);
    String state = target == null ? null : PluginAuthNonce.issue();
    String verifier = target == null ? null : PluginAuthNonce.issue();
    String loginUrl;
    try {
      loginUrl = provider.startLogin(region, state, verifier);
      URI login = URI.create(loginUrl);
      if (!"https".equals(login.getScheme())
          || login.getHost() == null
          || login.getRawUserInfo() != null) {
        throw new IllegalArgumentException();
      }
    } catch (RuntimeException error) {
      throw DomainException.validation(RESOURCE, "plugin did not provide a valid login URL");
    }
    String authAttemptId = PluginAuthNonce.issue();
    configurationService.prepareAuth(
        ownerUserId,
        pluginId,
        PluginAuthNonce.hash(authAttemptId),
        region,
        target == null ? null : stateHash(target, state),
        verifier);
    PluginAuthPrepareDTO response = new PluginAuthPrepareDTO();
    response.setAuthAttemptId(authAttemptId);
    response.setLoginUrl(loginUrl);
    return response;
  }

  public PluginAuthStatus authStatus(Long owner, String pluginId, String attemptId) {
    requireInteractive(requirePlugin(pluginId));
    return attempt(owner, pluginId, attemptId)
        .map(PluginAuthAttemptRow::status)
        .orElse(PluginAuthStatus.INACTIVE);
  }

  public PluginAuthStatus completeAuth(
      Long owner, String pluginId, String attemptId, String callbackUrl) {
    AuthProvider provider = requireInteractive(requirePlugin(pluginId)).provider();
    return attempt(owner, pluginId, attemptId)
        .map(row -> complete(row, provider, callbackUrl))
        .orElse(PluginAuthStatus.INACTIVE);
  }

  /** The public browser return can locate only the state bound to this installed provider. */
  public void acceptAuthCallback(String pluginId, String state, String callbackUrl) {
    AuthProvider provider = requireInteractive(requirePlugin(pluginId)).provider();
    URI target = callbackTarget(pluginId, provider);
    if (target == null || !PluginAuthNonce.isValidHandle(state)) {
      throw invalidCallback();
    }
    configurationService
        .findAuthByState(pluginId, stateHash(target, state))
        .ifPresent(row -> complete(row, provider, callbackUrl));
  }

  private PluginAuthStatus complete(
      PluginAuthAttemptRow row, AuthProvider provider, String callbackUrl) {
    URI target = callbackTarget(row.pluginId(), provider);
    if (callbackUrl == null
        || callbackUrl.isBlank()
        || callbackUrl.length() > 16_384
        || (target != null && !callbackUrl.startsWith(target.toASCIIString() + "?"))) {
      throw invalidCallback();
    }
    String state;
    try {
      state = provider.validateCallback(row.region(), callbackUrl);
    } catch (RuntimeException error) {
      throw invalidCallback();
    }
    if (target == null
        ? (state != null || row.stateHash() != null)
        : (!PluginAuthNonce.isValidHandle(state)
            || !stateHash(target, state).equals(row.stateHash()))) {
      throw invalidCallback();
    }
    if (row.status() != PluginAuthStatus.PENDING) {
      return row.status();
    }
    Optional<PluginAuthAttemptRow> claimed = configurationService.claimAuth(row);
    if (claimed.isEmpty()) {
      return currentStatus(row);
    }
    PluginAuthAttemptRow claim = claimed.get();
    PluginAuthSpec.Interactive spec = requireInteractive(requirePlugin(row.pluginId()));
    PluginCredentialMaterial material;
    try {
      material = provider.completeLogin(row.region(), callbackUrl, row.verifier());
    } catch (RuntimeException error) {
      log.debug(
          "Plugin {} login ended without a credential: {}",
          row.pluginId(),
          error.getClass().getSimpleName());
      configurationService.finishUnsuccessfulAuth(
          claim,
          error instanceof PluginAuthRejectedException
                  || error instanceof PluginRenewalNotSentException
              ? PluginAuthStatus.FAILED
              : PluginAuthStatus.UNCERTAIN);
      return currentStatus(row);
    }
    if (material == null || !material.usable(spec, claim.region(), clock.instant())) {
      configurationService.finishUnsuccessfulAuth(claim, PluginAuthStatus.UNCERTAIN);
      return currentStatus(row);
    }
    configurationService.completeAuth(claim, material);
    return currentStatus(row);
  }

  private PluginAuthStatus currentStatus(PluginAuthAttemptRow row) {
    return configurationService
        .findAuth(row.ownerUserId(), row.pluginId(), row.nonceHash())
        .map(PluginAuthAttemptRow::status)
        .orElse(PluginAuthStatus.INACTIVE);
  }

  private Optional<PluginAuthAttemptRow> attempt(Long owner, String pluginId, String attemptId) {
    if (!PluginAuthNonce.isValidHandle(attemptId)) {
      throw DomainException.validation(
          RESOURCE, "authAttemptId must be a canonical attempt handle");
    }
    return configurationService.findAuth(owner, pluginId, PluginAuthNonce.hash(attemptId));
  }

  private static String stateHash(URI target, String state) {
    return Sha256.hex("kk-studio:plugin-oauth-state:" + state + ":" + target.toASCIIString());
  }

  private static URI callbackTarget(String pluginId, AuthProvider provider) {
    URI target = provider.callbackUri();
    if (target != null
        && (!"https".equals(target.getScheme())
            || target.getHost() == null
            || target.getRawUserInfo() != null
            || target.getRawQuery() != null
            || target.getRawFragment() != null
            || !("/plugin-auth/" + pluginId + "/callback").equals(target.getRawPath()))) {
      throw DomainException.validation(RESOURCE, "plugin callback registration is invalid");
    }
    return target;
  }

  private static DomainException invalidCallback() {
    return DomainException.validation(RESOURCE, "plugin rejected the auth callback");
  }

  public void disconnect(Long ownerUserId, String pluginId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    configurationService.disconnect(ownerUserId, pluginId);
  }

  /** 对本节点当前实例执行一次显式只读连接检查；请求版本必须等于本节点已应用的版本。 */
  public PluginConnectionCheckDTO checkConnection(
      Long ownerUserId, String pluginId, long expectedVersion) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    requirePlugin(pluginId);
    try (PluginCatalogRuntime.Lease lease = catalogRuntime.acquire(ownerUserId, pluginId)) {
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
      return dto;
    }
  }

  private PluginDTO describe(Long ownerUserId, Plugin plugin) {
    String pluginId = plugin.descriptor().pluginId();
    PluginConfigurationRow desired = configuration(ownerUserId, plugin);
    PluginCatalogRuntime runtime = catalogRuntime;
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
      Long ownerUserId,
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
    PluginAuthKindDTO authKind = authKindOf(plugin);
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
    Optional<PluginCatalogSnapshot.ConfiguredPlugin> applied =
        snapshot != null ? applied(snapshot, pluginId) : Optional.empty();
    long appliedVersion = applied.map(entry -> entry.config().revision()).orElse(0L);
    // 首读配置后、租用快照前可能已有新修订提交并应用。
    if (appliedVersion > desired.version()) {
      desired = configuration(ownerUserId, plugin);
    }
    dto.setConfiguration(configurationOf(plugin, desired, configuredSecrets));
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

  private PluginConfigurationRow configuration(Long ownerUserId, Plugin plugin) {
    PluginDescriptor descriptor = plugin.descriptor();
    String pluginId = descriptor.pluginId();
    return configurations
        .find(ownerUserId, pluginId)
        .orElseGet(
            () ->
                new PluginConfigurationRow(
                    pluginId, 1L, plugin.configurationSchema().defaultsJson()));
  }

  private Plugin requirePlugin(String pluginId) {
    return registry.find(pluginId).orElseThrow(() -> DomainException.notFound(RESOURCE));
  }

  private static PluginAuthSpec.Interactive requireInteractive(Plugin plugin) {
    if (plugin.authenticationSpec() instanceof PluginAuthSpec.Interactive interactive) {
      return interactive;
    }
    throw DomainException.validation(
        RESOURCE, "plugin does not provide interactive authentication");
  }

  private static PluginAuthKindDTO authKindOf(Plugin plugin) {
    return switch (plugin.authenticationSpec()) {
      case PluginAuthSpec.Interactive interactive -> new PluginAuthKindDTO.Interactive(
          interactive.regions(),
          callbackTarget(plugin.descriptor().pluginId(), interactive.provider()) != null);
      case PluginAuthSpec.StaticKey staticKey -> new PluginAuthKindDTO.StaticKey(
          staticKey.secretField());
      case PluginAuthSpec.None ignored -> null;
    };
  }
}
