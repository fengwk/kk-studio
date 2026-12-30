package fun.fengwk.kkstudio.web.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import fun.fengwk.kkstudio.platform.cluster.ClusterNodeLifecycle;
import fun.fengwk.kkstudio.platform.harness.dispatch.HarnessWorkDispatcher;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.web.WebTestApplication;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Web 组合根的 worker 生命周期集成测试（Testcontainers PostgreSQL，{@code workers-enabled=true}）。
 *
 * <p>上下文启动时注册 dispatcher periodic poll 与应用共享 PostgreSQL notification bus。测试分别验证 Work NOTIFY
 * 立即唤醒以及无通知时 periodic poll 兜底，最终都经 dispatcher drain -&gt; claim -&gt; ThreadProcessor quiescent
 * complete 删除 work 行。
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = WebTestApplication.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HarnessRuntimePostgresqlLifecycleIntegrationTest {

  private static final Long SESSION_ID = 9_900_000L;
  private static final Long ROOT_ENTRY_ID = 9_900_001L;
  private static final Long THREAD_ID = 9_900_002L;
  private static final String CREATION_REQUEST_HASH =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("kk_studio_web_runtime_test");

  static {
    POSTGRES.start();
    // 上下文创建期装配 bean 会读取 system_setting 默认行：应用唯一 V1 baseline（schema 模块的
    // db/migration/V1__schema.sql，含 Harness 表与 system_setting 默认行），否则缺行会导致上下文启动失败。
    try (Connection connection = newConnection()) {
      resetSchema(connection);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot apply baseline schema", error);
    }
  }

  @DynamicPropertySource
  static void overrideDataSource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.driver-class-name", Driver.class::getName);
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("kk-studio.harness.runtime.workers-enabled", () -> "true");
    registry.add("kk-studio.harness.dispatcher.poll-interval", () -> "10s");
  }

  @Autowired
  @Qualifier("harnessRuntimeLifecycle")
  private SmartLifecycle harnessRuntimeLifecycle;

  @Autowired
  @Qualifier("chatSpaceScheduleLifecycle")
  private SmartLifecycle scheduleLifecycle;

  @Autowired private ClusterNodeLifecycle clusterNodeLifecycle;

  @Autowired private HarnessWorkDispatcher harnessWorkDispatcher;

  @Autowired private PostgresNotificationBus notificationBus;

  @Autowired
  @Qualifier("harnessDispatcherPollScheduler")
  private ExecutorService poll;

  @Autowired
  @Qualifier("harnessDispatcherDrainExecutor")
  private ExecutorService drain;

  @Autowired private JdbcTemplate jdbc;

  @BeforeEach
  void cleanSeededRows() {
    jdbc.update("delete from durable_work");
    jdbc.update("delete from harness_thread where id = ?", THREAD_ID);
    jdbc.update("delete from harness_entry where id = ?", ROOT_ENTRY_ID);
    jdbc.update("delete from harness_session where id = ?", SESSION_ID);
  }

  /** 停机先停应用任务，再排空内核；排空期间节点注册和变更通知仍然可用。启动顺序相反。 */
  @Test
  @Order(1)
  void runtimeStopsAfterApplicationTasksAndBeforeClusterServices() {
    int runtime = harnessRuntimeLifecycle.getPhase();
    assertTrue(scheduleLifecycle.getPhase() > runtime);
    assertTrue(clusterNodeLifecycle.getPhase() < runtime);
    assertTrue(notificationBus.getPhase() < runtime);
  }

  @Test
  @Order(1)
  void lifecycleStartsWorkersAndDueWorkIsProcessedToCompletion() throws Exception {
    assertTrue(harnessRuntimeLifecycle.isRunning(), "lifecycle must be running");
    assertTrue(notificationBus.isRunning(), "notification bus must be running");

    var paused = new CompletableFuture<Void>();
    var release = new CompletableFuture<Void>();
    var blocker =
        poll.submit(
            () -> {
              paused.complete(null);
              release.orTimeout(10, TimeUnit.SECONDS).join();
            });
    try {
      paused.get(5, TimeUnit.SECONDS);
      // Both executors are single-threaded. Finish startup and any already queued poll drain.
      drain.submit(() -> {}).get(5, TimeUnit.SECONDS);
      seedDueThreadWork();
      assertEquals(1, workRowCount(THREAD_ID));
      jdbc.execute("select pg_notify('durable_work', 'THREAD')");
      awaitTrue(
          () -> workRowCount(THREAD_ID) == 0, 5, "NOTIFY must complete work with polling paused");
    } finally {
      release.complete(null);
      blocker.get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  @Order(2)
  void periodicPollStillProcessesWorkWithoutNotification() throws Exception {
    assertTrue(harnessRuntimeLifecycle.isRunning());
    seedDueThreadWork();

    awaitTrue(
        () -> workRowCount(THREAD_ID) == 0,
        15,
        "periodic poll must recover due THREAD work without a notification");
  }

  @Test
  @Order(3)
  void lifecycleStopStopsDispatcherButKeepsApplicationNotificationBusRunning() {
    assertTrue(harnessRuntimeLifecycle.isRunning());
    assertTrue(notificationBus.isRunning());

    harnessRuntimeLifecycle.stop();

    assertFalse(harnessRuntimeLifecycle.isRunning());
    assertTrue(notificationBus.isRunning());
    assertNotNull(harnessWorkDispatcher, "dispatcher bean stays available after stop");
    harnessRuntimeLifecycle.stop();
  }

  // ROOT payload 必须是 canonical 完整快照。
  private static final String ROOT_PAYLOAD_JSON =
      """
      {"settings": {"agentId": "9007199254741163", "execution": \
      {"driver": "builtin", "settings": {"modelId": "9007199254741164", "variant": "default"}}}}
      """;

  private void seedDueThreadWork() {
    jdbc.update(
        "insert into harness_session (id, title, created_at) values (?, ?, now())",
        SESSION_ID,
        "lifecycle-test-session");
    jdbc.update(
        "insert into harness_entry (id, session_id, parent_entry_id, kind, payload,"
            + " path_turn_count, path_tool_call_count, created_at) values (?, ?, null, 'ROOT', ?::jsonb, 0, 0, now())",
        ROOT_ENTRY_ID,
        SESSION_ID,
        ROOT_PAYLOAD_JSON);
    jdbc.update(
        "insert into harness_thread (id, session_id, parent_thread_id, head_entry_id,"
            + " request_hash, name, root_thread_id, yolo_enabled_by_user_id, kind, max_output_tokens, execution_control,"
            + " input_through_sequence, next_command_sequence, version, created_at, updated_at)"
            + " values (?, ?, null, ?, ?, ?, ?, null, 'USER', null, 'RUNNABLE', 0, 1, 0, now(), now())",
        THREAD_ID,
        SESSION_ID,
        ROOT_ENTRY_ID,
        CREATION_REQUEST_HASH,
        "lifecycle-test-thread",
        THREAD_ID);
    jdbc.update(
        "insert into durable_work (target_kind, target_id, available_at, wake_version)"
            + " values ('THREAD', ?, now(), 1)",
        THREAD_ID);
  }

  private int workRowCount(Long threadId) {
    return jdbc.queryForObject(
        "select count(*) from durable_work where target_kind = 'THREAD' and target_id = ?",
        Integer.class,
        threadId);
  }

  private static void awaitTrue(BooleanSupplier condition, int timeoutSeconds, String message)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(50);
    }
    fail(message);
  }

  private static Connection newConnection() throws SQLException {
    return DriverManager.getConnection(
        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
  }

  private static void resetSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("drop schema if exists public cascade");
      statement.execute("create schema public");
    }
    // V1 baseline 提供 Harness Schema 与 system_setting 默认行。
    Flyway.configure()
        .dataSource(new SingleConnectionDataSource(connection, true))
        .locations("classpath:db/migration")
        .validateMigrationNaming(true)
        .load()
        .migrate();
  }
}
