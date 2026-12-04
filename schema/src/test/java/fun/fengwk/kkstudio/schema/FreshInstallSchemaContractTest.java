package fun.fengwk.kkstudio.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 全新安装 Schema 契约：在测试自己拥有的临时 PostgreSQL 里经 Flyway（生产建库的同一条路径）执行全部版本迁移，再用 SQL 探针（{@code
 * fresh-install-probes.sql}）验证数据库约束与关键索引契约。
 */
class FreshInstallSchemaContractTest {

  private static final String POSTGRES_IMAGE = "postgres:17-alpine";
  private static final String DATABASE = "kkstudio_schema_fresh_install";
  private static final String USERNAME = "kkstudio_schema";
  private static final String MIGRATION_LOCATION = "classpath:db/migration";
  private static final String PROBE_RESOURCE =
      "fun/fengwk/kkstudio/schema/fresh-install-probes.sql";
  private static final String PROBE_CONTAINER_PATH = "/tmp/fresh-install-probes.sql";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
          .withDatabaseName(DATABASE)
          .withUsername(USERNAME)
          .withPassword(USERNAME)
          .withCopyFileToContainer(
              MountableFile.forClasspathResource(PROBE_RESOURCE, 0644), PROBE_CONTAINER_PATH);

  @BeforeAll
  static void applyFreshInstallBaseline() {
    POSTGRES.start();
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations(MIGRATION_LOCATION)
        .validateMigrationNaming(true)
        .load()
        .migrate();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void freshInstallAppliesAllVersionedMigrations() throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "select version, type, success from flyway_schema_history order by installed_rank")) {
      assertTrue(rows.next());
      assertEquals(
          "1|SQL|t",
          rows.getString(1) + "|" + rows.getString(2) + "|" + (rows.getBoolean(3) ? "t" : "f"));
      assertTrue(!rows.next(), "the fresh-install baseline must be the only migration");
    }
  }

  @Test
  void postgresRejectsInvalidWritesThroughTheContractProbes() throws Exception {
    ExecResult result =
        POSTGRES.execInContainer(
            "psql",
            "-X",
            "-q",
            "-A",
            "-t",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            USERNAME,
            "-d",
            DATABASE,
            "-f",
            PROBE_CONTAINER_PATH);
    assertEquals(
        0,
        result.getExitCode(),
        () -> "probe run failed:\n" + result.getStdout() + result.getStderr());
    assertTrue(
        result.getStdout().contains("PASS target V1 database contract probes"),
        () -> "probe run reported no V1 contract PASS marker:\n" + result.getStdout());
  }
}
