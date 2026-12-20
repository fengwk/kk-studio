package fun.fengwk.kkstudio.platform.pluginhost.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.BoundedJsonWriter;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialMaterial;
import fun.fengwk.kkstudio.platform.plugin.PluginCredentialSnapshot;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient.DestinationException;
import fun.fengwk.kkstudio.platform.pluginhost.credential.FixedPluginCredentialAccess;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRow;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Plugin 管理面写入口：按所有者保存配置、管理认证尝试与写入或断开凭据。
 *
 * <p>保存配置在同一事务内以 version CAS 写普通值，并按秘密补丁（KEEP / SET / CLEAR）写入或删除凭据行。静态密钥的 {@code
 * contextFields}（例如目标地址）变化时，须经确认才丢弃旧凭据，避免把密钥发往新的目标。提交前用候选配置与候选凭据 configure
 * 一次目标插件，配置不可用时直接拒绝。提交时发布失效提示，订阅方据此唤醒刷新并重新读取权威状态。
 */
@Slf4j
public final class PluginConfigurationService {

  private static final String RESOURCE = "plugin";
  public static final String CHANGED_TOPIC = "plugin_changed";
  private static final Duration AUTH_ATTEMPT_TTL = Duration.ofMinutes(10);
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  private final PluginRegistry registry;
  private final PluginConfigurationRepository configurations;
  private final PluginCredentialRepository credentials;
  private final PluginAuthAttemptRepository authAttempts;
  private final Clock clock;
  private final PluginContextFactory contextFactory;
  private final PluginAgentDependencies agentDependencies;
  private final TransactionTemplate transactions;
  private final NotificationBus notificationBus;
  private final PluginHttpClient pluginHttpClient;

  public PluginConfigurationService(
      PluginRegistry registry,
      PluginConfigurationRepository configurations,
      PluginCredentialRepository credentials,
      PluginAuthAttemptRepository authAttempts,
      Clock clock,
      PluginContextFactory contextFactory,
      PluginAgentDependencies agentDependencies,
      PlatformTransactionManager transactionManager,
      NotificationBus notificationBus,
      PluginHttpClient pluginHttpClient) {
    this.registry = Objects.requireNonNull(registry, "registry");
    this.configurations = Objects.requireNonNull(configurations, "configurations");
    this.credentials = Objects.requireNonNull(credentials, "credentials");
    this.authAttempts = Objects.requireNonNull(authAttempts, "authAttempts");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.contextFactory = Objects.requireNonNull(contextFactory, "contextFactory");
    this.agentDependencies = Objects.requireNonNull(agentDependencies, "agentDependencies");
    this.transactions = new TransactionTemplate(transactionManager);
    this.notificationBus = Objects.requireNonNull(notificationBus, "notificationBus");
    this.pluginHttpClient = Objects.requireNonNull(pluginHttpClient, "pluginHttpClient");
  }

  /**
   * 保存普通配置与秘密补丁。
   *
   * @param ownerUserId 配置所有者
   * @param expectedVersion 期望的当前配置版本；不匹配即版本冲突
   * @param secretPatch 秘密字段补丁；省略的声明字段按 KEEP 处理
   * @param confirmCredentialReset 是否明确允许认证目标变化时丢弃已有凭据
   * @return 保存后的配置版本
   */
  public long configure(
      UUID ownerUserId,
      String pluginId,
      long expectedVersion,
      String valuesJson,
      Map<String, SecretUpdate> secretPatch,
      boolean confirmCredentialReset) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    Map<String, SecretUpdate> patch = requirePatch(plugin, secretPatch);
    String resolved;
    try {
      resolved = plugin.configurationSchema().resolveValues(valuesJson);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, "valuesJson must match the plugin schema");
    }
    String defaults = plugin.configurationSchema().defaultsJson();
    PluginAuthSpec authSpec = plugin.authenticationSpec();
    Set<String> secretFields = plugin.configurationSchema().secrets().keySet();
    PluginConfigurationRow snapshot =
        configurations
            .find(ownerUserId, pluginId)
            .orElse(new PluginConfigurationRow(ownerUserId, pluginId, 1L, defaults));
    if (snapshot.version() != expectedVersion) {
      throw conflict(expectedVersion, snapshot.version());
    }
    Optional<PluginCredentialRow> existing = credentials.find(ownerUserId, pluginId);
    boolean changed = contextChanged(authSpec, snapshot.valuesJson(), resolved);
    requireResetConfirmation(changed, existing, confirmCredentialReset);
    CredentialChange candidate = credentialChange(secretFields, changed, patch, existing);
    PluginConfig config = new PluginConfig(expectedVersion + 1, resolved);
    verifyConfigures(plugin, config, candidate, existing);
    validateOutboundDestinations(plugin, config);

    transactions.executeWithoutResult(
        status -> {
          agentDependencies.requireDeclaredAgents(
              ownerUserId, pluginId, expectedVersion + 1, resolved);
          configurations.insertIfMissing(ownerUserId, pluginId, defaults);
          PluginConfigurationRow current = lockConfiguration(ownerUserId, pluginId);
          if (current.version() != expectedVersion
              || !current.valuesJson().equals(snapshot.valuesJson())) {
            throw conflict(expectedVersion, current.version());
          }
          // 刷新凭据不锁配置行，因此也要锁住已有的凭据行直至提交。
          Optional<PluginCredentialRow> locked = credentials.lock(ownerUserId, pluginId);
          requireSameCredential(existing, locked);
          boolean lockedChanged = contextChanged(authSpec, current.valuesJson(), resolved);
          requireResetConfirmation(lockedChanged, locked, confirmCredentialReset);
          CredentialChange change = credentialChange(secretFields, lockedChanged, patch, locked);
          if (!configurations.update(ownerUserId, pluginId, expectedVersion, resolved)) {
            throw conflict(
                expectedVersion,
                configurations.find(ownerUserId, pluginId).orElseThrow().version());
          }
          switch (change.action()) {
            case WRITE -> credentials.upsertConnected(
                ownerUserId, pluginId, change.payloadJson(), null, null, null);
            case REMOVE -> credentials.delete(ownerUserId, pluginId);
            case NONE -> credentials.advanceGeneration(ownerUserId, pluginId);
          }
          publishChanged(ownerUserId);
        });
    return expectedVersion + 1;
  }

  /** 只读预览：候选值已由配置 schema 解析；实际保存时会重新检查所有者的凭据。 */
  public boolean wouldResetCredentials(
      UUID ownerUserId, String pluginId, PluginConfigurationRow current, String resolvedValues) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    String currentValues =
        current == null ? plugin.configurationSchema().defaultsJson() : current.valuesJson();
    return contextChanged(plugin.authenticationSpec(), currentValues, resolvedValues)
        && credentials.find(ownerUserId, pluginId).isPresent();
  }

  void prepareAuth(UUID ownerUserId, String pluginId, String nonceHash, String region) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    Plugin plugin = requirePlugin(pluginId);
    transactions.executeWithoutResult(
        status -> {
          configurations.insertIfMissing(
              ownerUserId, pluginId, plugin.configurationSchema().defaultsJson());
          long version = lockConfiguration(ownerUserId, pluginId).version();
          authAttempts.replace(
              new PluginAuthAttemptRow(
                  ownerUserId,
                  pluginId,
                  nonceHash,
                  version,
                  region,
                  clock.instant().plus(AUTH_ATTEMPT_TTL)));
        });
  }

  PluginAuthAttemptRow claimAuth(UUID ownerUserId, String pluginId, String nonceHash) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    String claimHash = PluginAuthNonce.hash(PluginAuthNonce.issue());
    return transactions.execute(
        status -> {
          long version = lockConfiguration(ownerUserId, pluginId).version();
          return authAttempts
              .claim(ownerUserId, pluginId, nonceHash, claimHash, version, clock.instant())
              .orElseThrow(PluginConfigurationService::invalidAttempt);
        });
  }

  /** 消费有效认领并替换凭据行；消费与写入同成同败。 */
  void completeAuth(PluginAuthAttemptRow claim, PluginCredentialMaterial material) {
    UUID ownerUserId = claim.ownerUserId();
    String pluginId = claim.pluginId();
    transactions.executeWithoutResult(
        status -> {
          PluginConfigurationRow current = lockConfiguration(ownerUserId, pluginId);
          if (current.version() != claim.configVersion()
              || !authAttempts.consumeClaim(claim, clock.instant())) {
            throw invalidAttempt();
          }
          credentials.upsertConnected(
              ownerUserId,
              pluginId,
              material.payloadJson(),
              material.region(),
              material.expiresAt(),
              material.nextRefreshAt());
          bumpRevision(ownerUserId, current);
          publishChanged(ownerUserId);
        });
  }

  /** 断连：同时作废认证尝试与现有凭据；凭据变化时推进配置修订。 */
  public void disconnect(UUID ownerUserId, String pluginId) {
    Objects.requireNonNull(ownerUserId, "ownerUserId");
    requirePlugin(pluginId);
    transactions.executeWithoutResult(
        status -> {
          PluginConfigurationRow current = lockConfiguration(ownerUserId, pluginId);
          authAttempts.delete(ownerUserId, pluginId);
          if (credentials.find(ownerUserId, pluginId).isPresent()) {
            credentials.delete(ownerUserId, pluginId);
            bumpRevision(ownerUserId, current);
            publishChanged(ownerUserId);
          }
        });
  }

  private PluginConfigurationRow lockConfiguration(UUID ownerUserId, String pluginId) {
    return configurations
        .lock(ownerUserId, pluginId)
        .orElseThrow(() -> DomainException.notFound(RESOURCE));
  }

  private void bumpRevision(UUID ownerUserId, PluginConfigurationRow current) {
    if (!configurations.update(
        ownerUserId, current.pluginId(), current.version(), current.valuesJson())) {
      throw conflict(
          current.version(),
          configurations
              .find(ownerUserId, current.pluginId())
              .orElseThrow(() -> DomainException.notFound(RESOURCE))
              .version());
    }
  }

  private void publishChanged(UUID ownerUserId) {
    notificationBus.publish(CHANGED_TOPIC, ownerUserId.toString());
  }

  private static DomainException invalidAttempt() {
    return DomainException.validation(
        RESOURCE, "auth attempt is unknown, expired, superseded or stale");
  }

  private static void requireSameCredential(
      Optional<PluginCredentialRow> snapshot, Optional<PluginCredentialRow> current) {
    long expectedVersion = snapshot.map(PluginCredentialRow::version).orElse(0L);
    long currentVersion = current.map(PluginCredentialRow::version).orElse(0L);
    if (expectedVersion != currentVersion
        || !snapshot
            .map(PluginCredentialRow::generation)
            .equals(current.map(PluginCredentialRow::generation))) {
      throw DomainException.versionConflict("plugin credential", expectedVersion, currentVersion);
    }
  }

  private static void requireResetConfirmation(
      boolean changed, Optional<PluginCredentialRow> existing, boolean confirmed) {
    if (changed && existing.isPresent() && !confirmed) {
      throw DomainException.conflict(
          "PLUGIN_CREDENTIAL_RESET_CONFIRMATION", "plugin credential reset requires confirmation");
    }
  }

  /** 由补丁与 context 字段变化决定本次对凭据行的动作。 */
  private static CredentialChange credentialChange(
      Set<String> secretFields,
      boolean contextChanged,
      Map<String, SecretUpdate> patch,
      Optional<PluginCredentialRow> existing) {
    boolean touched =
        patch.values().stream()
            .anyMatch(operation -> operation.operation() != SecretUpdate.Operation.KEEP);
    if (!touched && !contextChanged) {
      return CredentialChange.NONE;
    }
    ObjectNode payload = new ObjectNode(NODES);
    if (!contextChanged && existing.isPresent()) {
      payload = declaredPayload(secretFields, existing.get().payloadJson());
    }
    for (Map.Entry<String, SecretUpdate> operation : patch.entrySet()) {
      switch (operation.getValue().operation()) {
        case SET -> payload.put(operation.getKey(), operation.getValue().value());
        case CLEAR -> payload.remove(operation.getKey());
        case KEEP -> {
          // 保留（context 变化时旧值已被丢弃）。
        }
      }
    }
    if (payload.isEmpty()) {
      return existing.isPresent() ? CredentialChange.REMOVE : CredentialChange.NONE;
    }
    String payloadJson =
        BoundedJsonWriter.write(payload, PluginCredentialMaterial.MAX_PAYLOAD_UTF8_BYTES);
    if (payloadJson == null) {
      throw DomainException.validation(
          RESOURCE, "secret patch payload must not exceed the credential budget");
    }
    return new CredentialChange(CredentialAction.WRITE, payloadJson);
  }

  private static boolean contextChanged(PluginAuthSpec authSpec, String before, String after) {
    if (authSpec.contextFields().isEmpty()) {
      return false;
    }
    JsonNode previous = JsonValues.readTree(before);
    JsonNode next = JsonValues.readTree(after);
    for (String field : authSpec.contextFields()) {
      if (!Objects.equals(previous.get(field), next.get(field))) {
        return true;
      }
    }
    return false;
  }

  private void validateOutboundDestinations(Plugin plugin, PluginConfig config) {
    Set<URI> destinations;
    try {
      destinations = plugin.outboundDestinations(config);
    } catch (IllegalArgumentException error) {
      throw DomainException.validation(RESOURCE, "plugin rejected the configuration");
    }
    for (URI destination : destinations) {
      try {
        pluginHttpClient.validate(destination);
      } catch (DestinationException error) {
        throw DomainException.validation(
            RESOURCE,
            plugin.descriptor().name()
                + " destination rejected by outbound policy: "
                + error.getMessage());
      }
    }
  }

  /** 用候选配置与候选凭据 configure 一次目标插件；失败即拒绝保存。 */
  private void verifyConfigures(
      Plugin plugin,
      PluginConfig config,
      CredentialChange change,
      Optional<PluginCredentialRow> existing) {
    String pluginId = plugin.descriptor().pluginId();
    PluginCredentialSnapshot candidate =
        switch (change.action()) {
          case WRITE -> new PluginCredentialSnapshot(
              UUID.randomUUID(), pluginId, null, null, 0, change.payloadJson());
          case REMOVE -> null;
          case NONE -> existing
              .map(
                  row ->
                      new PluginCredentialSnapshot(
                          row.generation(),
                          pluginId,
                          row.region(),
                          row.expiresAt(),
                          row.version(),
                          row.payloadJson()))
              .orElse(null);
        };
    try (PluginInstance ignored =
        plugin.configure(
            config, contextFactory.create(new FixedPluginCredentialAccess(candidate)))) {
      // configure 成功即可；实例立即关闭。
    } catch (RuntimeException error) {
      log.debug(
          "Plugin {} rejected the candidate configuration: {}",
          pluginId,
          error.getClass().getSimpleName());
      throw DomainException.validation(RESOURCE, "plugin rejected the configuration");
    }
  }

  /** 已有载荷限制到 schema 声明的秘密字段，避免把不透明内容带入静态补丁。 */
  private static ObjectNode declaredPayload(Set<String> secretFields, String payloadJson) {
    JsonNode node = JsonValues.readTree(payloadJson);
    ObjectNode declared = new ObjectNode(NODES);
    for (String field : secretFields) {
      JsonNode value = node.get(field);
      if (value != null) {
        declared.set(field, value);
      }
    }
    return declared;
  }

  private static Map<String, SecretUpdate> requirePatch(
      Plugin plugin, Map<String, SecretUpdate> secretPatch) {
    Map<String, SecretUpdate> patch = new LinkedHashMap<>();
    if (secretPatch == null) {
      return patch;
    }
    boolean interactive = plugin.authenticationSpec() instanceof PluginAuthSpec.DeepLink;
    for (Map.Entry<String, SecretUpdate> entry : secretPatch.entrySet()) {
      if (!plugin.configurationSchema().secrets().containsKey(entry.getKey())) {
        // 字段名来自请求体，绝不回显。
        throw DomainException.validation(
            RESOURCE, "secret patch must name a declared secret field");
      }
      SecretUpdate operation = Objects.requireNonNull(entry.getValue(), "secretPatch value");
      if (interactive && operation.operation() != SecretUpdate.Operation.KEEP) {
        throw DomainException.validation(
            RESOURCE, "interactive credentials are replaced by login completion");
      }
      patch.put(entry.getKey(), operation);
    }
    return patch;
  }

  private Plugin requirePlugin(String pluginId) {
    return registry.find(pluginId).orElseThrow(() -> DomainException.notFound(RESOURCE));
  }

  private static DomainException conflict(long expected, long actual) {
    return DomainException.versionConflict(RESOURCE, expected, actual);
  }

  private enum CredentialAction {
    NONE,
    WRITE,
    REMOVE
  }

  private record CredentialChange(CredentialAction action, String payloadJson) {
    static final CredentialChange NONE = new CredentialChange(CredentialAction.NONE, null);
    static final CredentialChange REMOVE = new CredentialChange(CredentialAction.REMOVE, null);
  }
}
