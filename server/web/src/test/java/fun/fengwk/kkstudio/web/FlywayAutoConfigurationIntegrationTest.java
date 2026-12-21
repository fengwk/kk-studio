package fun.fengwk.kkstudio.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 验证 Spring Boot 4 的 Flyway 自动配置在启动全新 PostgreSQL 数据库时自动执行迁移。
 *
 * <p>PostgreSQL 容器仅启动空库，严禁测试前进行任何手工 Flyway 迁移、SQL 引导或容器初始化脚本。 真实 {@link SpringBootTest} 必须依赖 Spring
 * Boot 的 Flyway auto-configuration 成功就绪， 并确保依赖数据库表的 bean（如装配期读取 {@code system_setting} 的组件）能够正常启动。
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, classes = WebTestApplication.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FlywayAutoConfigurationIntegrationTest {

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("kk_studio_flyway_test");

  static {
    POSTGRES.start();
  }

  @Autowired private DataSource dataSource;
  @LocalServerPort private int serverPort;

  @DynamicPropertySource
  static void configureDatabase(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.driver-class-name", Driver.class::getName);
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("spring.flyway.enabled", () -> "true");
    registry.add(
        "spring.flyway.locations", () -> "classpath:db/migration,classpath:db/seed/fixture");
    registry.add("kk-studio.harness.runtime.workers-enabled", () -> "false");
  }

  @Test
  void webContextAutoMigratesBaselineAndFixtureSeedThroughDataSource() throws Exception {
    // 启动真实 web 上下文走的是 Boot 自动配置，而不是直接操作 Flyway 测试基座。
    assertTrue(serverPort > 0);
    try (Connection conn = dataSource.getConnection();
        Statement st = conn.createStatement()) {
      try (ResultSet history =
          st.executeQuery(
              "select count(*) from flyway_schema_history"
                  + " where success = true and (version = '1'"
                  + " or (version is null and description = 'fixture seed'))")) {
        assertTrue(history.next());
        assertEquals(2L, history.getLong(1), "V1 and fixture seed must be recorded");
      }
      try (ResultSet unexpectedMigration =
          st.executeQuery(
              "select count(*) from flyway_schema_history"
                  + " where version is not null"
                  + " and version <> '1'")) {
        assertTrue(unexpectedMigration.next());
        assertEquals(
            0L, unexpectedMigration.getLong(1), "only the canonical V1 migration is known");
      }
      // upstream_model_id 只对 MODEL 行必填（GROUP 行为 null），由 kind 形状约束而不是列级 NOT NULL 保证。
      try (ResultSet modelIdColumn =
          st.executeQuery(
              "select count(*) from information_schema.columns"
                  + " where table_schema = 'public'"
                  + " and table_name = 'model'"
                  + " and column_name = 'upstream_model_id' and is_nullable = 'YES'")) {
        assertTrue(modelIdColumn.next());
        assertEquals(1L, modelIdColumn.getLong(1), "GROUP has no wire upstream_model_id");
      }
      try (ResultSet kindColumn =
          st.executeQuery(
              "select count(*) from information_schema.columns where table_schema='public'"
                  + " and table_name='model' and column_name='kind' and is_nullable='NO'")) {
        assertTrue(kindColumn.next());
        assertEquals(1L, kindColumn.getLong(1));
      }
      // 列可空不等于放宽 MODEL：形状约束必须拒绝缺失 wire id，GROUP 则合法。
      SQLException invalidModel =
          assertThrows(
              SQLException.class,
              () ->
                  st.executeUpdate(
                      "insert into model(id,owner_user_id,name,kind,provider_id,config)"
                          + " values (md5('kkstudio:test:missing-wire')::uuid,"
                          + " '00000000-0000-0000-0000-000000000001', 'missing-wire', 'MODEL',"
                          + " md5('kkstudio:fixture:provider:stub')::uuid, '{}'::jsonb)"));
      assertEquals("23514", invalidModel.getSQLState());
      assertTrue(invalidModel.getMessage().contains("ck_model_shape"));
      try {
        assertEquals(
            1,
            st.executeUpdate(
                "insert into model(id,owner_user_id,name,kind,config)"
                    + " values (md5('kkstudio:test:group-without-wire')::uuid,"
                    + " '00000000-0000-0000-0000-000000000001', 'group-without-wire', 'GROUP',"
                    + " '{}'::jsonb)"));
        try (ResultSet group =
            st.executeQuery(
                "select count(*) from model where name='group-without-wire'"
                    + " and kind='GROUP' and upstream_model_id is null and provider_id is null"
                    + " and config is not null")) {
          assertTrue(group.next());
          assertEquals(1L, group.getLong(1));
        }
      } finally {
        st.executeUpdate("delete from model where name='group-without-wire'");
      }
      try (ResultSet seed =
          st.executeQuery("select count(*) from agent where name = 'default-assistant'")) {
        assertTrue(seed.next());
        assertEquals(1L, seed.getLong(1), "fixture seed must be visible through the data-source");
      }
      try (ResultSet retiredTables =
          st.executeQuery(
              "select count(*) from information_schema.tables"
                  + " where table_schema = 'public' and table_name in ('chat', 'chat_session')")) {
        assertTrue(retiredTables.next());
        assertEquals(0L, retiredTables.getLong(1));
      }
      // Schema 模块验证结构清单；这里只确认自动迁移的新库已可支撑 Web 的两条关键路径。
      try (ResultSet tables =
          st.executeQuery(
              "select count(*) from information_schema.tables"
                  + " where table_schema = 'public' and table_type = 'BASE TABLE'"
                  + " and table_name in ('cluster_node', 'chat_space_member')")) {
        assertTrue(tables.next());
        assertEquals(
            2L,
            tables.getLong(1),
            "V1 must create cluster routing and chat-space membership tables");
      }
    }
  }
}
