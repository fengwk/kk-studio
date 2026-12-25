package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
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
import fun.fengwk.kkstudio.platform.plugin.PluginResourceGateway;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptResources;
import fun.fengwk.kkstudio.platform.plugin.prompt.PluginPromptTasks;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRow;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * PostgreSQL integration proof for create-only plugin import and transaction rollback on stale CAS.
 */
class ConfigSyncPluginImportPostgresIntegrationTest {

  private static final String PLUGIN_ID = "configsync.static.plugin";
  private static final UUID OWNER_USER_ID = new UUID(0L, 1L);
  private static final String IMPORTED_VALUES =
      "{\"endpoint\":\"https://v1.example.com\",\"label\":\"portable\"}";

  private static DataSource dataSource;
  private static JdbcClient jdbc;

  private PlatformTransactionManager transactionManager;
  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private ConfigSyncApplier applier;

  @BeforeAll
  static void beforeAll() throws SQLException {
    try (Connection connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
    }
    dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
    }
    jdbc.sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, 'configsync-owner', 'test', 'USER')")
        .param("id", OWNER_USER_ID)
        .update();

    PluginRegistry registry = ConfigSyncFixtures.registry(new StaticKeyPlugin());
    transactionManager = new DataSourceTransactionManager(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbc);
    credentialRepository = new PluginCredentialRepository(jdbc);
    PluginAuthAttemptRepository authAttemptRepository = new PluginAuthAttemptRepository(jdbc);
    AgentRepository agentRepository = new AgentRepository(jdbc);
    PluginAgentDependencies agentDependencies =
        new PluginAgentDependencies(registry, configurationRepository, agentRepository);
    PluginConfigurationService configurationService =
        new PluginConfigurationService(
            registry,
            configurationRepository,
            credentialRepository,
            authAttemptRepository,
            new PluginContextFactory(
                new DatabasePluginCredentialStore(credentialRepository, Clock.systemUTC()),
                mock(PluginResourceGateway.class),
                () -> mock(PluginPromptTasks.class),
                mock(PluginPromptResources.class)),
            agentDependencies,
            transactionManager,
            new NoopNotificationBus());

    applier =
        new ConfigSyncApplier(
            jdbc,
            mock(ProviderService.class),
            new ProviderRepository(jdbc),
            mock(ModelRepository.class),
            mock(ModelService.class),
            agentRepository,
            mock(AgentService.class),
            mock(EnvironmentService.class),
            configurationService,
            agentDependencies);
  }

  @Test
  void stalePluginRevisionRollsBackImplicitDefaultRowThenPortableCreateSucceeds() {
    ConfigSyncPlan stale = pluginPlan(2L);
    assertThrows(DomainException.class, () -> applyInTransaction(stale));
    assertTrue(
        configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty(),
        "failed CAS must roll back the default configuration row inserted in the transaction");

    applyInTransaction(pluginPlan(1L));

    PluginConfigurationRow imported =
        configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow();
    assertEquals(2L, imported.version());
    assertEquals(JsonValues.readTree(IMPORTED_VALUES), JsonValues.readTree(imported.valuesJson()));
    assertTrue(credentialRepository.find(OWNER_USER_ID, PLUGIN_ID).isEmpty());
  }

  private static ConfigSyncPlan pluginPlan(long expectedVersion) {
    return new ConfigSyncPlan(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(new ConfigSyncPlan.PluginImport(PLUGIN_ID, expectedVersion, IMPORTED_VALUES)),
        List.of(),
        List.of());
  }

  private void applyInTransaction(ConfigSyncPlan plan) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(status -> applier.apply(OWNER_USER_ID, plan));
  }

  private static final class NoopNotificationBus implements NotificationBus {
    @Override
    public void publish(String topic, String payload) {}

    @Override
    public void publishAll(String topic, List<String> payloads) {}

    @Override
    public void subscribe(String topic, Consumer<String> onMessage, Runnable onResync) {}
  }

  private static final class StaticKeyPlugin implements Plugin {
    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "config",
                Map.of(
                    "endpoint", new StringSchema("endpoint"),
                    "label", new StringSchema("label")),
                Set.of(),
                false),
            "{\"endpoint\":\"https://api.example.com\",\"label\":\"default\"}",
            Map.of("apiKey", "synthetic API key"));

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "ConfigSync static plugin", "1.0");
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
