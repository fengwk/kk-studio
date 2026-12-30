package fun.fengwk.kkstudio.platform.harness.store;

import org.flywaydb.core.Flyway;
import org.postgresql.Driver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.common.id.IdGenerator;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 整个进程共用一个 PostgreSQL 容器，并用一次真实 V1 Flyway 迁移生成只读模板库；每个 contract 测试的 reset 都从该模板克隆固定测试库。
 *
 * <p>模板库与测试库只存在于本进程独占的 Testcontainers 容器内。模板库在静态初始化时由 schema 模块的 {@code classpath:db/migration}
 * 迁移一次，随后禁止连接；测试库是唯一允许应用连接、且每次 reset 都会整体删除并重建的库。
 */
final class PostgresqlHarnessStoreFixture {

  static void seedEnvironment(Long id) {
    JdbcTemplate jdbc = new JdbcTemplate(DATA_SOURCE);
    Long owner = TestIds.id(384307168157543082L);
    jdbc.update(
        "insert into user_account(id, username, password_hash, role) values (?, 'exit-owner', 'x', 'USER') on conflict do nothing",
        owner);
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb) on conflict do nothing",
        id,
        owner,
        "exit-" + id);
  }

  /** 模板库名固定为内部常量，不接受测试或外部配置覆盖。 */
  private static final String TEMPLATE_DATABASE = "kk_studio_harness_template";

  /** 应用 DataSource 固定的测试库名；测试不得连接其他数据库，也不得复用 schema 做并行共享。 */
  private static final String TEST_DATABASE = "kk_studio_harness_test";

  private static final Pattern DATABASE_IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,62}");

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("kk_studio")
          .withUsername("kk_studio")
          .withPassword("kk_studio");

  private static final DataSource ADMIN_DATA_SOURCE;

  private static final DataSource DATA_SOURCE;

  private static final AtomicLong ID_GENERATOR = new AtomicLong(1);

  static {
    POSTGRES.start();
    ADMIN_DATA_SOURCE = dataSource(POSTGRES.getJdbcUrl());
    initializeTemplate();
    DATA_SOURCE = dataSource(databaseUrl(TEST_DATABASE));
  }

  private PostgresqlHarnessStoreFixture() {}

  static HarnessStore resetAndCreate() {
    reset();
    return create();
  }

  static HarnessStore create() {
    return create(DATA_SOURCE);
  }

  static HarnessStore create(DataSource dataSource) {
    PlatformTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    return new PostgresqlBuiltinHarnessStore(
        dataSource, transactionManager, idGenerator(), notificationBus(dataSource));
  }

  static NotificationBus notificationBus(DataSource dataSource) {
    return new PostgresNotificationBus(
        new JdbcTemplate(dataSource),
        Set.of(),
        () -> Duration.ofSeconds(1),
        () -> Duration.ofSeconds(1));
  }

  private static final AtomicLong FIXTURE_IDS = new AtomicLong(100_000);

  /** Matches the reserved child candidate supplied by SpawnTestSupport.acceptAndJoin. */
  static Long spawnedThreadId(Long invocationId) {
    return TestIds.id(100_000L + invocationId);
  }

  static Long nextFixtureId() {
    return FIXTURE_IDS.getAndIncrement();
  }

  static IdGenerator idGenerator() {
    return ID_GENERATOR::getAndIncrement;
  }

  static DataSource dataSource() {
    return DATA_SOURCE;
  }

  /** 显式为合成控制身份补齐真实 user_account 行；须在 Store 事务或 SQL 计数前调用。 */
  static void seedAccounts(TurnIdentity... identities) {
    Set<Long> users = new LinkedHashSet<>();
    for (TurnIdentity identity : identities) {
      users.add(identity.actorId());
      users.add(identity.agent().ownerId());
      if (identity.placement() != null) {
        users.add(identity.placement().environmentOwnerId());
      }
    }
    insertAccounts(users);
  }

  static void seedAccounts(Long... userIds) {
    insertAccounts(new LinkedHashSet<>(List.of(userIds)));
  }

  private static void insertAccounts(Set<Long> users) {
    List<Object[]> batch = new ArrayList<>();
    for (Long user : users) {
      batch.add(new Object[] {user, user.toString()});
    }
    new JdbcTemplate(DATA_SOURCE)
        .batchUpdate(
            "insert into user_account (id, username, password_hash, role) values (?, ?, 'test-hash', 'USER') on conflict (id) do nothing",
            batch);
  }

  static String templateDatabaseName() {
    return TEMPLATE_DATABASE;
  }

  /**
   * 只执行一次真实 schema 模块 V1 迁移，之后将模板库标记为不可连接。
   *
   * <p>维护约定：模板库只能由本方法写入；测试库的任何 DML、DDL 或迁移历史变更都留在克隆副本中，不得回写模板。
   */
  private static void initializeTemplate() {
    String template = databaseIdentifier(TEMPLATE_DATABASE);
    executeAdmin("CREATE DATABASE " + template + " TEMPLATE template0");
    Flyway.configure()
        .dataSource(databaseUrl(TEMPLATE_DATABASE), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .validateMigrationNaming(true)
        .load()
        .migrate();
    List<Object[]> accounts = new ArrayList<>();
    accounts.add(new Object[] {TurnControlCommands.ACCOUNT_ACTOR, "turn-ctrl-actor"});
    accounts.add(new Object[] {TurnControlCommands.ACCOUNT_AGENT_OWNER, "turn-ctrl-agent-owner"});
    accounts.add(new Object[] {TurnControlCommands.ACCOUNT_ENV_OWNER, "turn-ctrl-env-owner"});
    accounts.add(new Object[] {TestIds.id(998), "turn-ctrl-placement-env"});
    new JdbcTemplate(
            new DriverManagerDataSource(
                databaseUrl(TEMPLATE_DATABASE), POSTGRES.getUsername(), POSTGRES.getPassword()))
        .batchUpdate(
            "insert into user_account (id, username, password_hash, role) values (?, ?, 'test-hash', 'USER')",
            accounts);
    // CREATE DATABASE ... TEMPLATE 只复制文件，不需要连接模板库；禁止连接可防止测试误写模板。
    executeAdmin("ALTER DATABASE " + template + " ALLOW_CONNECTIONS false");
  }

  /**
   * 删除并重建固定测试库，使其回到模板库的完整 V1 baseline。
   *
   * <p>串行化与 Long 重置保持原有契约。遗留连接由 PostgreSQL {@code DROP DATABASE} 自身的活动连接约束拒绝（SQLSTATE 55006），
   * 异常保留数据库 cause；绝不 terminate backend、预查会话或用 {@code DROP DATABASE ... WITH FORCE} 掩盖测试资源泄漏。
   */
  static synchronized void reset() {
    ID_GENERATOR.set(1L);
    FIXTURE_IDS.set(100_000);
    String test = databaseIdentifier(TEST_DATABASE);
    String template = databaseIdentifier(TEMPLATE_DATABASE);
    try (Connection connection = ADMIN_DATA_SOURCE.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      statement.execute("DROP DATABASE IF EXISTS " + test);
      statement.execute("CREATE DATABASE " + test + " TEMPLATE " + template);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot reset PostgreSQL Harness Store test database", error);
    }
  }

  private static void executeAdmin(String sql) {
    try (Connection connection = ADMIN_DATA_SOURCE.getConnection();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(true);
      statement.execute(sql);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot initialize PostgreSQL Harness Store template", error);
    }
  }

  private static DataSource dataSource(String url) {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(Driver.class.getName());
    dataSource.setUrl(url);
    dataSource.setUsername(POSTGRES.getUsername());
    dataSource.setPassword(POSTGRES.getPassword());
    return dataSource;
  }

  private static String databaseUrl(String database) {
    String url = POSTGRES.getJdbcUrl();
    int queryStart = url.indexOf('?');
    String base = queryStart < 0 ? url : url.substring(0, queryStart);
    String query = queryStart < 0 ? "" : url.substring(queryStart);
    return base.substring(0, base.lastIndexOf('/') + 1) + database + query;
  }

  private static String databaseIdentifier(String database) {
    if (!DATABASE_IDENTIFIER.matcher(database).matches()) {
      throw new IllegalArgumentException("unsafe fixed database identifier: " + database);
    }
    return database;
  }
}
