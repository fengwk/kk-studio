package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.common.schema.StringSchema;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.plugin.Plugin;
import fun.fengwk.kkstudio.platform.plugin.PluginAuthSpec;
import fun.fengwk.kkstudio.platform.plugin.PluginConfig;
import fun.fengwk.kkstudio.platform.plugin.PluginConfigSchema;
import fun.fengwk.kkstudio.platform.plugin.PluginContext;
import fun.fengwk.kkstudio.platform.plugin.PluginDescriptor;
import fun.fengwk.kkstudio.platform.plugin.PluginInstance;
import fun.fengwk.kkstudio.platform.plugin.PluginRegistry;
import fun.fengwk.kkstudio.platform.plugin.support.PluginHttpClient;
import fun.fengwk.kkstudio.platform.pluginhost.credential.DatabasePluginCredentialStore;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginAuthAttemptRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginConfigurationRepository;
import fun.fengwk.kkstudio.platform.pluginhost.persistence.PluginCredentialRepository;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginAgentDependencies;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginContextFactory;
import fun.fengwk.kkstudio.platform.pluginhost.testing.TestPluginFixtures;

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

/** PostgreSQL coverage for owner-scoped Agent dependencies declared by plugin configuration. */
class PluginAgentDependencyPostgresIntegrationTest {

  private static final UUID OWNER_USER_ID = new UUID(0L, 1L);
  private static final UUID OTHER_USER_ID = new UUID(0L, 2L);
  private static final UUID PROVIDER_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
  private static final UUID MODEL_ID = UUID.fromString("20000000-0000-0000-0000-000000000001");
  private static final String PLUGIN_ID = "configsync.dep.plugin";
  private static final UUID AGENT_ID = UUID.fromString("30000000-0000-0000-0000-000000000001");
  private static final UUID HIGH_SIGNED_AGENT_ID =
      UUID.fromString("80000000-0000-0000-0000-000000000001");
  private static final String AGENT_NAME = "declared-agent";
  private static final String VALUES_DECLARING = "{\"agentId\":\"" + AGENT_ID + "\"}";
  private static final String VALUES_MISSING =
      "{\"agentId\":\"30000000-0000-0000-0000-000000000002\"}";

  private static DataSource dataSource;
  private static JdbcClient jdbcClient;

  private NotificationBus notificationBus;
  private PluginConfigurationRepository configurationRepository;
  private PluginCredentialRepository credentialRepository;
  private PluginConfigurationService configurationService;

  @BeforeAll
  static void beforeAll() {
    dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbcClient = JdbcClient.create(dataSource);
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    insertUser(OWNER_USER_ID, "plugin-owner");
    insertUser(OTHER_USER_ID, "plugin-other");
    notificationBus = mock(NotificationBus.class);
    PluginRegistry registry = new PluginRegistry(List.of(new DeclaringPlugin()));
    PlatformTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    configurationRepository = new PluginConfigurationRepository(jdbcClient);
    credentialRepository = new PluginCredentialRepository(jdbcClient);
    PluginAuthAttemptRepository authAttemptRepository = new PluginAuthAttemptRepository(jdbcClient);
    AgentRepository agentRepository = new AgentRepository(jdbcClient);
    PluginAgentDependencies dependencies =
        new PluginAgentDependencies(registry, configurationRepository, agentRepository);
    configurationRepository.insertIfMissing(OWNER_USER_ID, PLUGIN_ID, "{}");
    configurationService =
        new PluginConfigurationService(
            registry,
            configurationRepository,
            credentialRepository,
            authAttemptRepository,
            Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC),
            new PluginContextFactory(
                new DatabasePluginCredentialStore(credentialRepository, Clock.systemUTC()),
                () -> null,
                () -> null,
                () -> null),
            dependencies,
            transactionManager,
            notificationBus,
            mock(PluginHttpClient.class));
  }

  @Test
  void configureRejectsMissingDeclaredAgentWithoutWriting() {
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                configurationService.configure(
                    OWNER_USER_ID, PLUGIN_ID, 1L, VALUES_MISSING, Map.of(), false));

    assertEquals("plugins reference a missing agent", error.getMessage());
    assertTrue(error.getCause() == null, "the dependency failure must not carry a cause");
    assertEquals(1L, currentRevision());
    assertEquals("{}", currentValues());
    assertEquals(0L, credentialRowCount());
    verify(notificationBus, never()).publish("plugin_changed", OWNER_USER_ID.toString());
  }

  @Test
  void configureAcceptsAgentOwnedByThePluginActor() {
    insertAgent(OWNER_USER_ID);

    assertEquals(
        2L,
        configurationService.configure(
            OWNER_USER_ID, PLUGIN_ID, 1L, VALUES_DECLARING, Map.of(), false));

    assertEquals(VALUES_DECLARING, currentValues());
    verify(notificationBus).publish("plugin_changed", OWNER_USER_ID.toString());
  }

  @Test
  void locksMultipleAgentsInPostgresUuidOrder() {
    insertAgent(OWNER_USER_ID);
    jdbcClient
        .sql(
            "insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt,"
                + " config) values (:id, :owner, 'high-signed-agent', 'builtin', :model, 'test',"
                + " '{\"tools\":[],\"useProjectSkills\":false}'::jsonb)")
        .param("id", HIGH_SIGNED_AGENT_ID)
        .param("owner", OWNER_USER_ID)
        .param("model", MODEL_ID)
        .update();

    AgentRepository agentRepository = spy(new AgentRepository(jdbcClient));
    PluginAgentDependencies dependencies =
        new PluginAgentDependencies(
            new PluginRegistry(List.of(new DeclaringPlugin())),
            configurationRepository,
            agentRepository);
    List<UUID> postgresOrder =
        jdbcClient
            .sql("select id from agent where owner_user_id = :owner order by id")
            .param("owner", OWNER_USER_ID)
            .query(UUID.class)
            .list();

    assertEquals(List.of(AGENT_ID, HIGH_SIGNED_AGENT_ID), postgresOrder);
    // Java's natural UUID order is signed, so the old TreeSet would lock these in reverse order.
    new TransactionTemplate(new DataSourceTransactionManager(dataSource))
        .executeWithoutResult(
            status ->
                dependencies.requireDeclaredAgents(
                    OWNER_USER_ID,
                    List.of(
                        new PluginAgentDependencies.Declaration(
                            PLUGIN_ID, 1L, "{\"agentId\":\"" + HIGH_SIGNED_AGENT_ID + "\"}"),
                        new PluginAgentDependencies.Declaration(PLUGIN_ID, 1L, VALUES_DECLARING))));

    InOrder lockOrder = inOrder(agentRepository);
    lockOrder.verify(agentRepository).getByIdForUpdate(OWNER_USER_ID, AGENT_ID);
    lockOrder.verify(agentRepository).getByIdForUpdate(OWNER_USER_ID, HIGH_SIGNED_AGENT_ID);
  }

  @Test
  void anotherUsersSameNamedAgentDoesNotSatisfyDeclaredDependency() {
    insertAgent(OTHER_USER_ID);

    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                configurationService.configure(
                    OWNER_USER_ID, PLUGIN_ID, 1L, VALUES_DECLARING, Map.of(), false));

    assertEquals("plugins reference a missing agent", error.getMessage());
    assertTrue(error.getCause() == null, "the dependency failure must not carry a cause");
    assertEquals(1L, currentRevision());
    assertEquals("{}", currentValues());
    assertEquals(0L, credentialRowCount());
    verify(notificationBus, never()).publish("plugin_changed", OWNER_USER_ID.toString());
  }

  private void insertUser(UUID id, String username) {
    jdbcClient
        .sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, :username, 'test', 'USER')")
        .param("id", id)
        .param("username", username)
        .update();
  }

  private void insertAgent(UUID owner) {
    jdbcClient
        .sql(
            "insert into provider (id, owner_user_id, name, kind, config)"
                + " values (:id, :owner, 'plugin-dependency-provider', 'openai', '{}'::jsonb)")
        .param("id", PROVIDER_ID)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into model (id, owner_user_id, name, kind, provider_id, upstream_model_id, config)"
                + " values (:id, :owner, 'plugin-dependency-model', 'MODEL', :provider,"
                + " 'synthetic-model', '{}'::jsonb)")
        .param("id", MODEL_ID)
        .param("owner", owner)
        .param("provider", PROVIDER_ID)
        .update();
    jdbcClient
        .sql(
            "insert into agent (id, owner_user_id, name, driver, default_model_id, system_prompt,"
                + " config) values (:id, :owner, :name, 'builtin', :model, 'test prompt',"
                + " '{\"tools\":[],\"useProjectSkills\":false}'::jsonb)")
        .param("id", AGENT_ID)
        .param("owner", owner)
        .param("name", AGENT_NAME)
        .param("model", MODEL_ID)
        .update();
  }

  private long credentialRowCount() {
    return jdbcClient
        .sql(
            "select count(*) from plugin_credential"
                + " where owner_user_id = :owner and plugin_id = :plugin")
        .param("owner", OWNER_USER_ID)
        .param("plugin", PLUGIN_ID)
        .query(Long.class)
        .single();
  }

  private long currentRevision() {
    return configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow().version();
  }

  private String currentValues() {
    return configurationRepository.find(OWNER_USER_ID, PLUGIN_ID).orElseThrow().valuesJson();
  }

  private static final class DeclaringPlugin implements Plugin {

    private static final PluginConfigSchema SCHEMA =
        new PluginConfigSchema(
            new InputSchema(
                "config",
                Map.of("agentId", new StringSchema("declared agent UUID")),
                Set.of(),
                false),
            "{}",
            Map.of());

    @Override
    public PluginDescriptor descriptor() {
      return new PluginDescriptor(PLUGIN_ID, "Synthetic dependency plugin", "1.0.0");
    }

    @Override
    public PluginConfigSchema configurationSchema() {
      return SCHEMA;
    }

    @Override
    public PluginAuthSpec authenticationSpec() {
      return new PluginAuthSpec.None();
    }

    @Override
    public PluginInstance configure(PluginConfig config, PluginContext context) {
      return TestPluginFixtures.emptyInstance();
    }

    @Override
    public Set<String> agentIdFields(PluginConfig config) {
      return Set.of("agentId");
    }
  }
}
