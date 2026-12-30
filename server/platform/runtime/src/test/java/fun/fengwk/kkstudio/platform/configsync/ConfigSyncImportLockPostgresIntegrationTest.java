package fun.fengwk.kkstudio.platform.configsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.model.provider.ProviderType;
import fun.fengwk.kkstudio.harness.model.provider.impl.ProviderModelDiscovery;
import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.catalog.ProviderService;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentService;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderCreateDTO;
import fun.fengwk.kkstudio.platform.catalog.dto.ProviderDTO;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.environment.EnvironmentRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.McpServerService;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.pluginhost.service.PluginConfigurationService;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Real PostgreSQL proof that independent create-only imports serialize on the shared advisory lock.
 */
class ConfigSyncImportLockPostgresIntegrationTest {

  private static final String ALPHA = "import-lock-alpha";
  private static final String BETA = "import-lock-beta";
  private static final String GAMMA = "import-lock-gamma";
  private static final String DELTA = "import-lock-delta";

  private static DataSource dataSource;
  private static JdbcClient jdbcClient;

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
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    jdbcClient
        .sql(
            "insert into user_account (id, username, password_hash, role)"
                + " values (:id, 'configsync-import-lock-owner', 'test', 'USER')")
        .param("id", ConfigSyncFixtures.OWNER_USER_ID)
        .update();
  }

  @Test
  void sharedAdvisoryLockSerializesSeparateCreateOnlyImports() throws Exception {
    CountDownLatch firstCreateEntered = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    PlatformTransactionManager transactions = new DataSourceTransactionManager(dataSource);
    ConfigSyncApplier first =
        applier(gatedProviderService(ALPHA, firstCreateEntered, releaseFirst));
    ConfigSyncApplier second = applier(providerService(new ProviderRepository(jdbcClient)));
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<Void> firstImport =
          executor.submit(
              () -> {
                apply(transactions, first, List.of(providerSpec(ALPHA), providerSpec(BETA)));
                return null;
              });
      assertTrue(
          firstCreateEntered.await(30, TimeUnit.SECONDS),
          "first import must enter its provider create before the second starts");

      Future<Void> secondImport =
          executor.submit(
              () -> {
                apply(transactions, second, List.of(providerSpec(GAMMA), providerSpec(DELTA)));
                return null;
              });
      awaitBlockedImportLock();
      assertEquals(
          0L, providerCount(), "neither transaction is committed while the first holds the lock");

      releaseFirst.countDown();
      firstImport.get(30, TimeUnit.SECONDS);
      secondImport.get(30, TimeUnit.SECONDS);
    } finally {
      releaseFirst.countDown();
      shutdown(executor);
    }

    assertEquals(List.of(ALPHA, BETA, DELTA, GAMMA), providerNames());
    assertEquals(0L, waitingImportLocks(), "committed imports release the transaction lock");
  }

  private static void apply(
      PlatformTransactionManager transactions,
      ConfigSyncApplier applier,
      List<ConfigSyncParser.ProviderSpec> providers) {
    new TransactionTemplate(transactions)
        .execute(
            status -> {
              applier.apply(ConfigSyncFixtures.OWNER_USER_ID, plan(providers));
              return null;
            });
  }

  private static ConfigSyncApplier applier(ProviderService providers) {
    return new ConfigSyncApplier(
        jdbcClient,
        providers,
        new ProviderRepository(jdbcClient),
        mock(ModelRepository.class),
        mock(ModelService.class),
        mock(AgentRepository.class),
        mock(AgentService.class),
        mock(EnvironmentService.class),
        mock(PluginConfigurationService.class),
        mock(McpServerService.class),
        mock(EnvironmentRepository.class));
  }

  private static ProviderService providerService(ProviderRepository repository) {
    return providerService(repository, null, null, null);
  }

  private static ProviderService providerService(
      ProviderRepository repository,
      String gatedName,
      CountDownLatch entered,
      CountDownLatch release) {
    JsonMapper mapper = JsonMapper.builder().build();
    return new ProviderService(
        repository,
        new AgentEditableSupport(),
        mock(ProviderModelDiscovery.class),
        mock(ModelRepository.class),
        new ModelRuntimeConfigParser(mapper),
        TestIds.generator()) {
      @Override
      public ProviderDTO createProvider(Long ownerUserId, ProviderCreateDTO createDTO) {
        ProviderDTO created = super.createProvider(ownerUserId, createDTO);
        if (gatedName != null && gatedName.equals(createDTO.getName())) {
          entered.countDown();
          awaitRelease(release);
        }
        return created;
      }
    };
  }

  private static ProviderService gatedProviderService(
      String gatedName, CountDownLatch entered, CountDownLatch release) {
    return providerService(new ProviderRepository(jdbcClient), gatedName, entered, release);
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      if (!release.await(30, TimeUnit.SECONDS)) {
        throw new AssertionError("first import was not released");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while first import held the lock");
    }
  }

  private static ConfigSyncPlan plan(List<ConfigSyncParser.ProviderSpec> providers) {
    return new ConfigSyncPlan(
        providers, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of());
  }

  private static ConfigSyncParser.ProviderSpec providerSpec(String name) {
    ProviderCreateDTO properties = new ProviderCreateDTO();
    properties.setName(name);
    properties.setProviderType(ProviderType.OPENAI);
    properties.setDescription("created " + name);
    properties.setBaseUrl("https://api.example.com");
    return new ConfigSyncParser.ProviderSpec(name, properties);
  }

  private static void awaitBlockedImportLock() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (System.nanoTime() < deadline) {
      if (waitingImportLocks() > 0) {
        return;
      }
      Thread.onSpinWait();
    }
    throw new AssertionError("second import did not wait on the shared config import lock");
  }

  private static long waitingImportLocks() {
    return jdbcClient
        .sql(
            """
                select count(*) from pg_locks where locktype = 'advisory'
                  and classid = :namespace and objid = :key and objsubid = 2 and not granted
                """)
        .param("namespace", ConfigSyncApplier.IMPORT_LOCK_NAMESPACE)
        .param("key", ConfigSyncApplier.IMPORT_LOCK_KEY)
        .query(Long.class)
        .single();
  }

  private static long providerCount() {
    return jdbcClient.sql("select count(*) from provider").query(Long.class).single();
  }

  private static List<String> providerNames() {
    return jdbcClient.sql("select name from provider order by name").query(String.class).list();
  }

  private static void shutdown(ExecutorService executor) {
    executor.shutdown();
    try {
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "concurrent imports must exit");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for concurrent imports");
    } finally {
      executor.shutdownNow();
    }
  }
}
