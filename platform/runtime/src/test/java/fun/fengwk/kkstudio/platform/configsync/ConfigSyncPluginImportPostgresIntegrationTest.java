package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.harness.api.entry.ModelSelection;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinExecution;
import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.platform.catalog.definition.Agent;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;
import fun.fengwk.kkstudio.platform.secret.SecretUpdate;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsService;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 配置同步「插件普通配置导入」的真实 PostgreSQL 契约测试。
 *
 * <p>只在这里对真实库、真实事务管理器与真实提交服务成立：
 *
 * <ol>
 *   <li>计划到写入之间被删除的依赖 Agent 不会改变插件配置修订，必须由事务内的依赖重检发现；此时此前写入的 provider 行与插件配置全部回滚，且没有任何 afterCommit
 *       通知。
 *   <li>普通配置导入（秘密补丁恒为空）改变静态密钥的目标地址时，必须明确授权才删除已保存的密钥，绝不把它带到新目标。通知只在提交后触发，事务内不可观测。
 * </ol>
 *
 * <p>合成 Plugin 只用公共 API 声明普通值、秘密与依赖，不引用任何具体插件实现，也不访问网络或真实凭据。
 */
class ConfigSyncPluginImportPostgresIntegrationTest {

  private static final String DEPENDENT_PLUGIN_ID = "configsync.dep.plugin";
  private static final String STATIC_PLUGIN_ID = "configsync.static.plugin";
  private static final String DEPENDENCY_AGENT = "configsync-dep-agent";
  private static final String SYNTHETIC_SECRET = "synthetic-api-key-marker-24680";
  private static final String PROVIDER_NAME = "configsync-provider";
  private static final String MODEL_PROVIDER = "configsync-model-provider";
  private static final String MODEL_NAME = "configsync-model";
  private static final UUID OWNER_USER_ID = new UUID(0L, 1L);
  private static final UUID MODEL_PROVIDER_ID = new UUID(0L, 2L);
  private static final UUID MODEL_ID = new UUID(0L, 3L);

  /** 已补齐默认值的规范普通值文本：与 schema.resolveValues 输出恒等。 */
  private static final String VALUES_V1 =
      "{\"endpoint\":\"https://v1.example.com\",\"label\":\"default\"}";

  private static final String VALUES_V2 =
      "{\"endpoint\":\"https://v2.example.com\",\"label\":\"default\"}";

  private static DataSource dataSource;
  private static JdbcClient jdbcClient;

  private final Instant now = Instant.parse("2026-10-01T12:00:00Z");
  private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
  private final AtomicInteger dispatcherWakes = new AtomicInteger();
  private final AtomicInteger catalogWakes = new AtomicInteger();
  private final NotificationBus notificationBus =
      new NotificationBus() {
        @Override
        public void publish(String topic, String payload) {
          Runnable notifySubscribers =
              () -> {
                catalogWakes.incrementAndGet();
                dispatcherWakes.incrementAndGet();
              };
          if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                  @Override
                  public void afterCommit() {
                    notifySubscribers.run();
                  }
                });
          } else {
            notifySubscribers.run();
          }
        }

        @Override
        public void publishAll(String topic, List<String> payloads) {
          payloads.forEach(payload -> publish(topic, payload));
        }

        @Override
        public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {}
      };

  private PluginRegistry registry;
  private PluginAgentDependencies pluginAgentDependencies;
  private PlatformTransactionManager transactionManager;
  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private PluginAuthAttemptRepository authAttemptRepository;
  private PluginConfigurationService configurationService;
  private AgentRepository definitionRepository;
  private ConfigSyncApplier applier;
  private ProviderService providerService;

  @BeforeAll
  static void beforeAll() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbcClient = JdbcClient.create(dataSource);
  }

  @BeforeEach
  void setUp() throws Exception {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    dispatcherWakes.set(0);
    catalogWakes.set(0);
    jdbcClient
        .sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, 'configsync-owner', 'test', 'USER')")
        .param("id", OWNER_USER_ID)
        .update();
    registry =
        ConfigSyncFixtures.registry(
            new ConfigSyncFixtures.AgentDependencyPlugin(DEPENDENT_PLUGIN_ID),
            new StaticKeyPlugin());
    transactionManager = new DataSourceTransactionManager(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbcClient);
    credentialRepository = new PluginCredentialRepository(jdbcClient);
    authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
    definitionRepository = new AgentRepository(jdbcClient);

    pluginAgentDependencies =
        new PluginAgentDependencies(registry, configurationRepository, definitionRepository);
    configurationService =
        new PluginConfigurationService(
            registry,
            configurationRepository,
            credentialRepository,
            authAttemptRepository,
            clock,
            new PluginContextFactory(
                new DatabasePluginCredentialStore(credentialRepository, clock),
                () -> null,
                () -> null,
                () -> null),
            pluginAgentDependencies,
            transactionManager,
            notificationBus);

    // provider 服务是唯一真实库写入的替身：只在同一事务内真插一行 provider，用于证明它随插件失败一起回滚。
    providerService = mock(ProviderService.class);
    when(providerService.importProvider(any(), any(), any()))
        .thenAnswer(
            invocation -> {
              jdbcClient
                  .sql(
                      "insert into provider"
                          + " (id, owner_user_id, name, provider_type, config)"
                          + " values (gen_random_uuid(), :ownerUserId, :name, 'openai', '{}'::jsonb)")
                  .param("ownerUserId", OWNER_USER_ID)
                  .param("name", invocation.getArgument(1, ProviderCreateDTO.class).getName())
                  .update();
              return null;
            });

    applier =
        new ConfigSyncApplier(
            jdbcClient,
            providerService,
            mock(ProviderRepository.class),
            mock(ModelRepository.class),
            mock(ModelService.class),
            definitionRepository,
            mock(AgentService.class),
            mock(EnvironmentRepository.class),
            mock(EnvironmentService.class),
            mock(SystemSettingsService.class),
            configurationService,
            pluginAgentDependencies);
  }

  /** 计划形成后依赖 Agent 消失：事务内重检必须让此前写入与插件配置一起回滚，且不触发任何提交后回调。 */
  @Test
  void deletedDependencyRollsBackProvidersAndPlugins() {
    seedCatalog();

    seedAgentModel();
    assertTrue(definitionRepository.create(agent(DEPENDENCY_AGENT)));
    ConfigSyncPlan plan =
        plan(
            List.of(providerSpec(PROVIDER_NAME)),
            List.of(
                new ConfigSyncPlan.PluginImport(
                    DEPENDENT_PLUGIN_ID,
                    1L,
                    "{\"promptAgentName\":\"" + DEPENDENCY_AGENT + "\"}")));

    // 计划与写入之间删除依赖：插件配置版本不变，CAS 无法发现它。
    var dependency = definitionRepository.getByName(OWNER_USER_ID, DEPENDENCY_AGENT);
    assertTrue(
        definitionRepository.deleteById(OWNER_USER_ID, dependency.id(), dependency.version()));

    DomainException error = assertThrows(DomainException.class, () -> applyInTransaction(plan));

    assertEquals("plugins reference a missing agent", error.getMessage());
    assertEquals(null, error.getCause(), "the recheck must not leak a cause");
    assertEquals(0L, count("select count(*) from provider where name = '" + PROVIDER_NAME + "'"));
    assertEquals(
        1L,
        configurationRepository.find(OWNER_USER_ID, DEPENDENT_PLUGIN_ID).orElseThrow().version());
    assertEquals(0, dispatcherWakes.get());
    assertEquals(0, catalogWakes.get(), "a rolled back import must not notify the catalog");
  }

  /** 未授权则整体回滚；已确认的认证目标变化才清除凭据并在提交后通知。 */
  @Test
  void ordinaryImportWithAChangedEndpointRequiresConfirmation() {
    seedCatalog();
    new TransactionTemplate(transactionManager)
        .execute(
            status ->
                configurationService.configure(
                    OWNER_USER_ID,
                    STATIC_PLUGIN_ID,
                    1L,
                    VALUES_V1,
                    Map.of("apiKey", SecretUpdate.set(SYNTHETIC_SECRET)),
                    false));
    assertEquals(
        "{\"apiKey\":\"" + SYNTHETIC_SECRET + "\"}",
        credentialRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).orElseThrow().payloadJson());
    int catalogWakesBeforeImport = catalogWakes.get();
    int dispatcherWakesBeforeImport = dispatcherWakes.get();

    // 导入只带普通值（无秘密字段）且秘密补丁恒为空：不复制、不恢复任何凭据。
    ConfigSyncPlan plan =
        plan(
            List.of(providerSpec(PROVIDER_NAME)),
            List.of(new ConfigSyncPlan.PluginImport(STATIC_PLUGIN_ID, 2L, VALUES_V2)));
    PluginConfigurationRow before =
        configurationRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).orElseThrow();
    ConfigSyncSnapshot snapshot =
        ConfigSyncFixtures.snapshotWithPlugins(
            List.of(), List.of(), List.of(), List.of(), List.of(before));
    assertEquals(
        List.of(STATIC_PLUGIN_ID), applier.pluginCredentialResets(OWNER_USER_ID, plan, snapshot));
    assertFalse(
        configurationService.wouldResetCredentials(
            OWNER_USER_ID, STATIC_PLUGIN_ID, before, VALUES_V1));
    DomainException error = assertThrows(DomainException.class, () -> applyInTransaction(plan));
    assertEquals("PLUGIN_CREDENTIAL_RESET_CONFIRMATION", error.reason());
    assertEquals(0L, count("select count(*) from provider where name = '" + PROVIDER_NAME + "'"));
    assertEquals(
        before, configurationRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).orElseThrow());
    assertTrue(credentialRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).isPresent());
    assertEquals(catalogWakesBeforeImport, catalogWakes.get());
    assertEquals(dispatcherWakesBeforeImport, dispatcherWakes.get());
    AtomicBoolean notifiedInsideTransaction = new AtomicBoolean();
    new TransactionTemplate(transactionManager)
        .execute(
            status -> {
              applier.apply(OWNER_USER_ID, plan, Set.of(STATIC_PLUGIN_ID));
              notifiedInsideTransaction.set(
                  dispatcherWakes.get() > dispatcherWakesBeforeImport
                      || catalogWakes.get() > catalogWakesBeforeImport);
              return null;
            });

    assertFalse(
        notifiedInsideTransaction.get(),
        "afterCommit callbacks must not be observable inside the import transaction");
    assertEquals(catalogWakesBeforeImport + 1, catalogWakes.get());
    assertEquals(dispatcherWakesBeforeImport + 1, dispatcherWakes.get());
    assertTrue(credentialRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).isEmpty());
    assertEquals(List.of(), applier.pluginCredentialResets(OWNER_USER_ID, plan, snapshot));
    PluginConfigurationRow current =
        configurationRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).orElseThrow();
    assertEquals(3L, current.version());
    assertEquals(VALUES_V2, current.valuesJson());
  }

  /** 无所有者配置行时以 schema 默认值与 revision 1 完成普通配置导入。 */
  @Test
  void importUsesDefaultRevisionAndValuesWhenOwnerHasNoPluginConfiguration() {
    ConfigSyncPlan plan =
        plan(List.of(), List.of(new ConfigSyncPlan.PluginImport(STATIC_PLUGIN_ID, 1L, VALUES_V1)));
    ConfigSyncSnapshot snapshot =
        ConfigSyncFixtures.snapshotWithPlugins(
            List.of(), List.of(), List.of(), List.of(), List.of());
    assertEquals(List.of(), applier.pluginCredentialResets(OWNER_USER_ID, plan, snapshot));

    new TransactionTemplate(transactionManager)
        .execute(
            status -> {
              applier.apply(OWNER_USER_ID, plan, Set.of());
              return null;
            });

    PluginConfigurationRow imported =
        configurationRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).orElseThrow();
    assertEquals(2L, imported.version());
    assertEquals(VALUES_V1, imported.valuesJson());
    assertTrue(credentialRepository.find(OWNER_USER_ID, STATIC_PLUGIN_ID).isEmpty());
  }

  /** 为已安装 Plugin 写入默认配置（version 1）。 */
  private void seedCatalog() {
    for (Plugin plugin : registry.plugins()) {
      configurationRepository.insertIfMissing(
          OWNER_USER_ID,
          plugin.descriptor().pluginId(),
          plugin.configurationSchema().defaultsJson());
    }
  }

  /** 外层真实事务边界：与应用中的 {@code @Transactional} 提交/回滚语义一致。 */
  private void applyInTransaction(ConfigSyncPlan plan) {
    new TransactionTemplate(transactionManager)
        .execute(
            status -> {
              applier.apply(OWNER_USER_ID, plan, Set.of());
              return null;
            });
  }

  private static ConfigSyncPlan plan(
      List<ConfigSyncParser.ProviderSpec> providers, List<ConfigSyncPlan.PluginImport> plugins) {
    return new ConfigSyncPlan(
        providers, List.of(), List.of(), List.of(), plugins, null, List.of(), List.of());
  }

  private static ConfigSyncParser.ProviderSpec providerSpec(String name) {
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName(name);
    properties.setProviderType(ProviderType.OPENAI);
    properties.setBaseUrl("https://api.example.com");
    properties.setCredential(SecretUpdate.set("synthetic"));
    return new ConfigSyncParser.ProviderSpec(name, properties);
  }

  /** Agent 的内置执行选择引用合成 provider 与 model。 */
  private static void seedAgentModel() {
    jdbcClient
        .sql(
            "insert into provider (id, owner_user_id, name, provider_type, config)"
                + " values (:id, :ownerUserId, :name, 'openai', '{}'::jsonb)")
        .param("id", MODEL_PROVIDER_ID)
        .param("ownerUserId", OWNER_USER_ID)
        .param("name", MODEL_PROVIDER)
        .update();
    jdbcClient
        .sql(
            "insert into model (id, owner_user_id, kind, provider_id, name, model_id, config)"
                + " values (:id, :ownerUserId, 'MODEL', :providerId, :name, :modelId, '{}'::jsonb)")
        .param("id", MODEL_ID)
        .param("ownerUserId", OWNER_USER_ID)
        .param("providerId", MODEL_PROVIDER_ID)
        .param("name", MODEL_NAME)
        .param("modelId", "synthetic-model")
        .update();
  }

  private static Agent agent(String name) {
    Agent agent =
        Agent.builder()
            .id(UUID.randomUUID())
            .ownerUserId(OWNER_USER_ID)
            .name(name)
            .driver(BuiltinExecution.DRIVER)
            .defaultModelId(MODEL_ID)
            .systemPrompt("prompt " + name)
            .execution(BuiltinExecution.of(new ModelSelection(MODEL_NAME, null)))
            .configJson("{\"tools\":[],\"skills\":[],\"subagents\":[]}")
            .version(0L)
            .build();
    return agent;
  }

  private static long count(String sql) {
    return jdbcClient.sql(sql).query(Long.class).single();
  }

  /** 合成静态密钥插件：普通值含一个认证目标字段。 */
  private static final class StaticKeyPlugin implements Plugin {

    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "config",
                Map.of(
                    "endpoint", new StringSchema("endpoint"), "label", new StringSchema("label")),
                Set.of(),
                false),
            "{\"endpoint\":\"https://api.example.com\",\"label\":\"default\"}",
            Map.of("apiKey", "synthetic API key"));

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(STATIC_PLUGIN_ID, "ConfigSync static plugin", "1.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.StaticKey("apiKey", Set.of("endpoint"));
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }
  }
}
