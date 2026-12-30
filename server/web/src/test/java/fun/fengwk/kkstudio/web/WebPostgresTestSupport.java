package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioAccountService;
import fun.fengwk.kkstudio.platform.account.StudioBrowserSession;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.realtime.PostgresqlRealtimeEventSource;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.pluginhost.catalog.PluginCatalogRuntime;
import fun.fengwk.kkstudio.platform.pluginhost.credential.PluginCredentialRefreshDispatcher;
import fun.fengwk.kkstudio.platform.settings.SystemSettingsChangeNotifier;

import javax.sql.DataSource;

import java.net.URI;
import java.net.http.HttpRequest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * web 模块 SpringBoot 测试的共享 PostgreSQL 支持。
 *
 * <p>使用进程级单例容器（而非 {@code @Container}），从而跨测试类复用缓存 Spring 上下文时 JDBC URL 保持稳定。本类在静态初始化阶段 即执行 baseline
 * 与 fixture seed 迁移，保证任何 Spring 上下文创建前 {@code system_setting} 等表与默认行已经存在 （SystemSettingsSnapshot
 * 在上下文启动时读取权威配置）。
 *
 * <p>插件没有全局配置行；需要持久化配置的测试应按用户设置，不从节点快照恢复数据库。
 *
 * <p>Schema 重置与后台数据库任务互斥：重置会 drop 并重建 {@code public} schema，因此 {@link #resetAndApplySchema} 先暂停本
 * Context 中确已运行的数据库后台生命周期（PostgreSQL notification bus、凭据刷新、存储维护）， 待 schema 与 fixture
 * seed/配置全部恢复后，只重启重置前运行的那一组。这里按具体 bean 暂停而不是枚举全部 Spring 生命周期，也不永久 {@code close} 它们，因此 Web 服务器与本测试私有
 * Processor 执行器不受影响。
 *
 * <p>通知总线异步重连；如果重置后立即进入测试，迟到的 resync 可能用数据库值覆盖测试写入的内存设置。基座在每个 Context 的生产订阅注册完毕后，给 control 和
 * realtime listener 各追加一个探针。重启后须等两个探针都收到新连接的 resync，保证该连接上排在探针之前的生产 resync 回调均已执行完毕，才进入子类的 setup
 * 和测试。
 *
 * <p>{@link DirtiesContext} 按类关闭本类的 Context：其他测试类缓存的 Context 不会在本类完成 schema 重置后继续用各自的后台任务访问共享库。
 *
 * <p>需要独立配置的 Runner 测试用 {@link #createIsolatedDatabase()} 在同一个物理容器上取自己的数据库。
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, classes = WebTestApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import({
  WebAccountMockMvcTestConfiguration.class,
  WebPostgresTestSupport.ResyncConfiguration.class
})
public abstract class WebPostgresTestSupport {

  private static final String FLYWAY_DISABLED = "false";
  private static final String WORKERS_DISABLED = "false";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("kk_studio_web_test");

  static {
    POSTGRES.start();
    // SystemSettingsSnapshot 作为共享启动快照，在上下文创建期读取一次 system_setting 默认行；任何 Spring 测试上下文加载前
    // 都必须先有 baseline + fixture seed 迁移，否则缺行上下文启动失败。@BeforeEach 仍负责每个测试前的
    // reset+remigrate。
    try (Connection conn = newConnection()) {
      resetAndMigrateDevDatabase(conn);
    } catch (SQLException error) {
      throw new ExceptionInInitializerError(error);
    }
  }

  /** 共享 PG 容器的 JDBC 地址；供需要额外应用上下文（跨节点集成）的测试复用同一实例。 */
  protected static String sharedJdbcUrl() {
    return POSTGRES.getJdbcUrl();
  }

  protected static String sharedJdbcUsername() {
    return POSTGRES.getUsername();
  }

  protected static String sharedJdbcPassword() {
    return POSTGRES.getPassword();
  }

  /** Server log output for PostgreSQL concurrency tests that must observe swallowed SQLSTATEs. */
  protected static String sharedPostgresLogs() {
    return POSTGRES.getLogs();
  }

  @Autowired private StudioAccountService accountService;

  @Autowired private WebAccountMockMvcTestConfiguration.AdminCredentials adminCredentials;

  @Autowired private HarnessStore harnessStore;

  @Autowired private HarnessRuntime harnessRuntime;

  @Autowired private PostCommitDispatcher postCommitDispatcher;

  @Autowired private PostgresNotificationBus notificationBus;

  @Autowired private ResyncBarrier resyncBarrier;

  @Autowired private PluginCatalogRuntime pluginCatalogRuntime;

  @Autowired private PluginCredentialRefreshDispatcher pluginCredentialRefreshDispatcher;

  @Autowired private StorageMaintenance storageMaintenance;

  @DynamicPropertySource
  static void overrideDataSource(DynamicPropertyRegistry registry) {
    // 新 Context 构造前先回到 baseline，不沿用上一个测试类的配置。
    try (Connection conn = newConnection()) {
      resetAndMigrateDevDatabase(conn);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot reset the shared web test database", error);
    }
    registry.add("spring.datasource.driver-class-name", Driver.class::getName);
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.flyway.enabled", () -> FLYWAY_DISABLED);
    registry.add("kk-studio.harness.runtime.workers-enabled", () -> WORKERS_DISABLED);
  }

  @BeforeEach
  final void resetAndApplySchema() throws Exception {
    // 共享 Schema 即将被 drop 重建：只暂停本 Context 中确已运行、且会直接访问数据库的后台生命周期。
    // 全部 stop 完成后才 reset；fixture seed 与配置恢复后只重启重置前运行的那一组，不用 close（永久关闭）。
    List<SmartLifecycle> pausedLifecycles =
        databaseLifecycles().stream().filter(SmartLifecycle::isRunning).toList();
    boolean restartBus = pausedLifecycles.contains(notificationBus);
    long controlBefore = restartBus ? resyncBarrier.control.pause() : 0;
    long realtimeBefore = restartBus ? resyncBarrier.realtime.pause() : 0;
    pausedLifecycles.forEach(SmartLifecycle::stop);
    pluginCatalogRuntime.clear();
    try (Connection conn = newConnection()) {
      resetBusinessSchema(conn);
      verifyDevSeed(conn);
    }
    adminCredentials.setToken(
        accountService
            .login(WebAccountTestFixture.ADMIN_USERNAME, WebAccountTestFixture.ADMIN_PASSWORD)
            .token());
    if (restartBus) {
      resyncBarrier.control.resume(notificationBus);
      resyncBarrier.realtime.resume(notificationBus);
    }
    pausedLifecycles.forEach(SmartLifecycle::start);
    if (restartBus) {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
      resyncBarrier.control.awaitAdvance(controlBefore, deadline);
      resyncBarrier.realtime.awaitAdvance(realtimeBefore, deadline);
    }
  }

  @AfterEach
  protected final void drainPostCommitWork() {
    postCommitDispatcher.stop();
    postCommitDispatcher.start();
  }

  /** Poll for a committed post-commit effect without changing dispatcher submission semantics. */
  protected final void awaitPostCommitEffect(BooleanSupplier effect, String description)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!effect.getAsBoolean() && System.nanoTime() < deadline) {
      TimeUnit.MILLISECONDS.sleep(25);
    }
    assertTrue(effect.getAsBoolean(), description);
  }

  static boolean executionTreeIdle(Long rootThreadId, List<ThreadStatus> statuses) {
    return statuses.stream().anyMatch(status -> rootThreadId.equals(status.thread().id()))
        && statuses.stream().allMatch(status -> status.runtimeStatus() == ThreadRuntimeStatus.IDLE);
  }

  /** TURN_END 先于执行退出确认提交；在整棵执行树确认退出前，新回合会以 TURN_BUSY 被拒绝。 */
  protected final void awaitExecutionTreeIdle(Long rootThreadId) throws InterruptedException {
    awaitPostCommitEffect(
        () -> {
          List<Long> threadIds =
              harnessStore.readSnapshot(
                  tx ->
                      tx.threads().listByRoot(rootThreadId).stream().map(ThreadState::id).toList());
          return executionTreeIdle(rootThreadId, harnessRuntime.getThreadStatuses(threadIds));
        },
        "execution tree " + rootThreadId + " did not become idle");
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class ResyncConfiguration {
    @Bean
    ResyncBarrier resyncBarrier() {
      return new ResyncBarrier();
    }
  }

  private static final class ResyncBarrier {
    private final ResyncProbe control =
        new ResyncProbe("control", SystemSettingsChangeNotifier.TOPIC);
    private final ResyncProbe realtime =
        new ResyncProbe("realtime", PostgresqlRealtimeEventSource.CHANNEL);
  }

  private static final class ResyncProbe {
    private final String listener;
    private final String topic;
    private boolean registered;
    private boolean paused;
    private long count;

    private ResyncProbe(String listener, String topic) {
      this.listener = listener;
      this.topic = topic;
    }

    private synchronized long pause() {
      // Ignore any last resync from the old listener between this checkpoint and stop().
      paused = true;
      return count;
    }

    private synchronized void resume(PostgresNotificationBus bus) {
      // First reset in this context: append while stopped, after all production registrations.
      if (!registered) {
        bus.subscribe(topic, ignored -> {}, () -> onResync(bus));
        registered = true;
      }
      paused = false;
    }

    private synchronized void onResync(PostgresNotificationBus bus) {
      // A timed-out stop may leave the old listener alive; start rejects it until it exits.
      if (!paused && bus.isRunning()) {
        count++;
        notifyAll();
      }
    }

    private synchronized void awaitAdvance(long before, long deadline) throws InterruptedException {
      while (count == before) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new AssertionError(
              "Timed out waiting for PostgreSQL notification "
                  + listener
                  + " listener to resync after schema reset");
        }
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
      }
    }
  }

  /** Build a raw HTTP request authenticated as the admin session created for this test reset. */
  protected final HttpRequest.Builder adminRequest(URI uri) {
    return adminRequestWithoutOrigin(uri)
        .header("Origin", uri.getScheme() + "://" + uri.getRawAuthority());
  }

  protected final HttpRequest.Builder adminRequestWithoutOrigin(URI uri) {
    return HttpRequest.newBuilder(uri).header("Cookie", adminCookieHeader());
  }

  /** Browser session cookie for clients that do not use {@link HttpRequest}. */
  protected final String adminCookieHeader() {
    return StudioBrowserSession.COOKIE + "=" + adminCredentials.token();
  }

  /**
   * Browser session cookie under the name the target's scheme requires ({@code __Host-} on HTTPS).
   */
  protected final String adminCookieHeader(URI target) {
    String name =
        "https".equals(target.getScheme())
            ? StudioBrowserSession.SECURE_COOKIE
            : StudioBrowserSession.COOKIE;
    return name + "=" + adminCredentials.token();
  }

  /** 与共享 Schema 直接竞争的后台生命周期；不枚举或停止其他 Spring 生命周期和服务器。 */
  private List<SmartLifecycle> databaseLifecycles() {
    return List.of(
        postCommitDispatcher,
        notificationBus,
        pluginCredentialRefreshDispatcher,
        storageMaintenance);
  }

  /**
   * 同物理容器上的独立数据库：全新 UUID 库 + baseline/fixture seed，供不加载 Web 上下文的 Runner 测试取得自己的 {@link
   * DataSource}；该库与共享 web 库互不可见。
   */
  public static DataSource createIsolatedDatabase() {
    String database = "kk_studio_web_isolated_" + UUID.randomUUID().toString().replace("-", "");
    try (Connection conn =
            DriverManager.getConnection(
                databaseUrl(POSTGRES.getDatabaseName()),
                POSTGRES.getUsername(),
                POSTGRES.getPassword());
        Statement statement = conn.createStatement()) {
      statement.execute("create database " + database);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot create an isolated test database", error);
    }
    DataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(), databaseUrl(database), POSTGRES.getUsername(), POSTGRES.getPassword());
    try (Connection conn = dataSource.getConnection()) {
      migrateDevDatabase(conn);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot migrate the isolated test database", error);
    }
    return dataSource;
  }

  private static Connection newConnection() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  /** 用容器暴露的真实 JDBC URL 替换库名，不自己拼主机与端口。 */
  private static String databaseUrl(String database) {
    String jdbcUrl = POSTGRES.getJdbcUrl();
    int prefix = "jdbc:postgresql://".length();
    int pathStart = jdbcUrl.indexOf('/', prefix);
    int queryStart = jdbcUrl.indexOf('?', pathStart);
    String suffix = queryStart < 0 ? "" : jdbcUrl.substring(queryStart);
    return jdbcUrl.substring(0, pathStart + 1) + database + suffix;
  }

  private static void resetAndMigrateDevDatabase(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      // 未暂停的定时清扫可能与重建互相等锁；推迟本连接的死锁检测，让会重试的后台事务成为被中止的一方。
      st.execute("set deadlock_timeout = '1min'");
      st.execute("drop schema public cascade");
      st.execute("create schema public");
    }
    migrateDevDatabase(conn);
  }

  /** Context 存活期间保留部署身份与发号租约。原表随业务 Schema 原子切换，避免并发续租丢失或第二个节点重领同一槽位。 */
  private static void resetBusinessSchema(Connection conn) throws SQLException {
    migrateDevDatabase(new SingleConnectionDataSource(conn, true), "fresh");
    conn.setAutoCommit(false);
    try (Statement st = conn.createStatement()) {
      st.execute("set local deadlock_timeout = '1min'");
      st.execute("drop table fresh.system_identity, fresh.snowflake_id_worker");
      st.execute("alter table public.system_identity set schema fresh");
      st.execute("alter table public.snowflake_id_worker set schema fresh");
      st.execute("drop schema public cascade");
      st.execute("alter schema fresh rename to public");
      conn.commit();
    } catch (SQLException error) {
      conn.rollback();
      throw error;
    }
  }

  private static void verifyDevSeed(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery("select count(*) from agent where name = 'default-assistant'")) {
      if (!rs.next() || rs.getLong(1) != 1L) {
        throw new IllegalStateException("fixture seed did not insert agent default-assistant");
      }
    }
  }

  private static void migrateDevDatabase(Connection conn) {
    // suppressClose 用于保留调用方管理的 JDBC 连接。
    migrateDevDatabase(new SingleConnectionDataSource(conn, true), "public");
  }

  private static void migrateDevDatabase(DataSource dataSource, String schema) {
    Flyway.configure()
        .defaultSchema(schema)
        .dataSource(dataSource)
        .locations("classpath:db/migration", "classpath:db/seed/fixture")
        .validateMigrationNaming(true)
        .load()
        .migrate();
  }
}
