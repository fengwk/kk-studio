package fun.fengwk.kkstudio.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 全新安装 Schema 契约：在测试自己拥有的临时 PostgreSQL 里经 Flyway（生产建库的同一条路径）执行全部版本迁移，再用 SQL 探针（{@code
 * fresh-install-probes.sql}）验证数据库约束与关键索引契约。
 */
class FreshInstallSchemaContractTest {

  private static final String POSTGRES_IMAGE = "postgres:17-alpine";
  private static final String DATABASE = "kkstudio_schema_fresh_install";
  private static final String USERNAME = "kkstudio_schema";
  private static final String MIGRATION_LOCATION = "classpath:db/migration";

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse(POSTGRES_IMAGE))
          .withDatabaseName(DATABASE)
          .withUsername(USERNAME)
          .withPassword(USERNAME);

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
  void everyForeignKeyToAPhysicallyDeletedParentHasALeadingIndex() throws SQLException {
    List<String> missing = new ArrayList<>();
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        PreparedStatement statement =
            connection.prepareStatement(
                """
                select c.conname,
                       child.relname as child_table,
                       parent.relname as parent_table,
                       (select array_agg(att.attname order by key.ord)
                        from unnest(c.conkey) with ordinality key(attnum, ord)
                        join pg_attribute att
                          on att.attrelid = c.conrelid and att.attnum = key.attnum) as columns,
                       exists (
                         select 1
                         from pg_index i
                         join pg_attribute ia
                           on ia.attrelid = i.indrelid and ia.attnum = i.indkey[0]
                         where i.indrelid = c.conrelid
                           and i.indisvalid
                           and i.indisready
                           and i.indnkeyatts >= 1
                           and i.indkey[0] <> 0
                           and i.indkey[0] = any(c.conkey)
                           and (i.indpred is null
                             or pg_get_expr(i.indpred, i.indrelid)
                                = '(' || ia.attname || ' IS NOT NULL)')
                       ) as covered
                from pg_constraint c
                join pg_class child on child.oid = c.conrelid
                join pg_class parent on parent.oid = c.confrelid
                join pg_namespace n on n.oid = child.relnamespace
                where c.contype = 'f' and n.nspname = 'public'
                order by child.relname, c.conname
                """);
        ResultSet rows = statement.executeQuery()) {
      while (rows.next()) {
        String child = rows.getString("child_table");
        String parent = rows.getString("parent_table");
        // user_account 只停用、不物理删除，指向它的外键不要求索引。
        if (parent.equals("user_account")) {
          continue;
        }
        if (!rows.getBoolean("covered")) {
          missing.add(
              rows.getString("conname")
                  + " "
                  + child
                  + "("
                  + String.join(", ", (String[]) rows.getArray("columns").getArray())
                  + ") -> "
                  + parent);
        }
      }
    }
    assertTrue(
        missing.isEmpty(),
        () -> "foreign keys to physically deleted parents need a leading index: " + missing);
  }

  @Test
  void controlIdentityLookupsCanUseTheirPartialIndexes() throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement()) {
      // On an empty database, check eligibility rather than PostgreSQL's cost preference.
      statement.execute("set enable_seqscan = off");
      assertIndexUsed(
          statement,
          "idx_harness_entry_control_authorization",
          """
          explain select id from harness_entry
          where kind in ('TURN_START', 'COMPACTION_START', 'NATIVE_LAUNCH', 'NATIVE_TERMINAL')
            and payload ->> 'identity' is not null
            and (payload ->> 'identity')::bigint = 9007199254740993
          """);
      assertIndexUsed(
          statement,
          "idx_harness_thread_command_control_authorization",
          """
          explain select thread_id from harness_thread_command
          where applied_entry_id is null and cancelled_at is null
            and payload ->> 'identity' is not null
            and (payload ->> 'identity')::bigint = 9007199254740993
          """);
    }
  }

  private static void assertIndexUsed(Statement statement, String index, String sql)
      throws SQLException {
    List<String> plan = new ArrayList<>();
    try (ResultSet rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        plan.add(rows.getString(1));
      }
    }
    assertTrue(plan.stream().anyMatch(line -> line.contains(index)), () -> index + ": " + plan);
  }

  @Test
  void postgresRejectsInvalidWritesThroughTheContractProbes() throws Exception {
    try (var input = getClass().getResourceAsStream("fresh-install-probes.sql");
        Connection connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Statement statement = connection.createStatement()) {
      assertNotNull(input);
      String script =
          Pattern.compile(":uuid\\(([0-9]+)\\)")
              .matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8))
              .replaceAll(match -> "'" + new UUID(0, Long.parseLong(match.group(1))) + "'::uuid");
      connection.setAutoCommit(false);
      try {
        int checked = 0;
        for (String sql : script.strip().split("(?m);\\h*$")) {
          if (statement.execute(sql)) {
            try (ResultSet rows = statement.getResultSet()) {
              assertTrue(rows.next(), () -> "empty probe: " + sql);
              do {
                checkProbe(connection, rows);
                checked++;
              } while (rows.next());
            }
          }
          assertTrue(
              !statement.getMoreResults() && statement.getUpdateCount() == -1,
              () -> "expected one statement per probe: " + sql);
        }
        assertTrue(checked > 0, "no V1 contract probes ran");
        // 回滚不会触发提交时的延迟检查，成功写入也必须满足全部约束。
        statement.execute("set constraints all immediate");
      } finally {
        connection.rollback();
      }
    }
  }

  private static void checkProbe(Connection connection, ResultSet row) throws SQLException {
    String label = row.getString(1);
    int columns = row.getMetaData().getColumnCount();
    if (columns == 2) {
      assertEquals(Boolean.TRUE, row.getObject(2), label);
      return;
    }
    assertTrue(columns == 3 || columns == 4, label);
    String sql = row.getString(2);
    Savepoint before = connection.setSavepoint();
    try (Statement write = connection.createStatement()) {
      PSQLException failure =
          assertThrows(
              PSQLException.class,
              () -> {
                write.execute(sql);
                // 在本次探针内检查延迟约束，避免污染后续用例。
                write.execute("set constraints all immediate");
              },
              label);
      assertEquals(row.getString(3), failure.getSQLState(), label);
      if (columns == 4) {
        var details = failure.getServerErrorMessage();
        assertNotNull(details, label);
        assertEquals(row.getString(4), details.getConstraint(), label);
      }
    } finally {
      connection.rollback(before);
      connection.releaseSavepoint(before);
    }
  }
}
