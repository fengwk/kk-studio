package fun.fengwk.kkstudio.platform.persistence.test;

import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.POSTGRES;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.applyBaseline;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.newConnection;
import static fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport.resetDatabase;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.orchestration.StorageMaintenance;
import fun.fengwk.kkstudio.platform.storage.StorageS3TestConfiguration;
import fun.fengwk.kkstudio.platformtest.PlatformTestApplication;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 非 Harness 业务集成测试的共享 Spring PostgreSQL Testcontainers 支持。
 *
 * <p>复用 {@link fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport}
 * 上声明的单一 {@code postgres:17-alpine} 容器，并将数据源配置连接到该容器，使 {@code PlatformTestApplication} 把 {@code
 * spring.datasource} 绑定到 PostgreSQL 而不是 H2。
 *
 * <p>禁用自动 Flyway；每个新 Spring 上下文启动前先重置并执行 baseline，保证启动快照从默认 {@code system_setting}
 * 行读取，而不是沿用上个测试类的配置。 {@link #resetAndApplySchema} 在每个测试前再次重置并迁移，保持数据库隔离。
 *
 * <p>共享 schema 重置要求每类结束后关闭上下文，释放连接池和后台维护后再运行下一类；数据库容器仍保持单例。
 *
 * <p>Docker 必须可用——不可用时容器启动失败，本测试也失败而非静默跳过。
 */
@SpringBootTest(classes = PlatformTestApplication.class)
@Import(StorageS3TestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PostgresSpringTestSupport {

  private static final String FLYWAY_DISABLED = "false";
  private static final String WORKERS_DISABLED = "false";

  @Autowired(required = false)
  private StorageMaintenance storageMaintenance;

  @Autowired private PostCommitDispatcher postCommitDispatcher;

  @DynamicPropertySource
  static void overrideDataSource(DynamicPropertyRegistry registry) {
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      applyBaseline(conn);
    } catch (SQLException error) {
      throw new IllegalStateException("cannot reset the platform test database", error);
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
    // Drain committed revocations before dropping their target tables; then run only against the
    // rebuilt schema.
    postCommitDispatcher.stop();
    // 共享测试容器会在测试间重建 public schema；先停掉真实后台维护，避免 reset 期间访问半迁移结构。
    if (storageMaintenance != null) {
      storageMaintenance.stop();
    }
    try (Connection conn = newConnection()) {
      resetDatabase(conn);
      migrateDatabase(conn);
    }
    if (storageMaintenance != null) {
      storageMaintenance.start();
    }
    postCommitDispatcher.start();
  }

  @AfterEach
  final void drainPostCommitWork() {
    postCommitDispatcher.stop();
  }

  /** 重写以选择某个明确的 Flyway profile migration 位置。 */
  protected void migrateDatabase(Connection conn) {
    applyBaseline(conn);
  }
}
