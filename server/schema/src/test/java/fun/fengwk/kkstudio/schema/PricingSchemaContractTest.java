package fun.fengwk.kkstudio.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Exercises each seed independently; no seed can rely on rows from another profile. */
class PricingSchemaContractTest {

  @SuppressWarnings("resource")
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("kkstudio_schema_profiles")
          .withUsername("kkstudio_schema")
          .withPassword("kkstudio_schema");

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void disposableSeedProvidesAdministrator() throws SQLException {
    assertProfile(
        "disposable",
        """
        select username = 'kkstudio' and role = 'ADMIN' and disabled_at is null
          from studio_user where id = '00000000-0000-0000-0000-000000000001'
        """);
  }

  @Test
  void e2eSeedProvidesOwnedAssetsAndReadApproval() throws SQLException {
    assertProfile(
        "e2e",
        """
        select exists (
            select from agent a join studio_user u on u.id = a.owner_user_id
            join model m on (m.owner_user_id, m.id) = (u.id, a.default_model_id)
            where u.username = 'kkstudio' and a.name = 'default-assistant' and a.driver = 'builtin'
              and m.name = 'MiniMax-M2.7'
        ) and exists (
            select from environment e join studio_user u on u.id = e.owner_user_id
            where u.username = 'kkstudio' and e.name = 'tool-e2e'
        ) and (config #> '{tool,permission,read}') = '[{"action":"ask","pattern":"*"}]'::jsonb
          from system_setting where id = 1
        """);
  }

  @Test
  void fixtureSeedProvidesOwnedModelWithCurrentPricingShape() throws SQLException {
    assertProfile(
        "fixture",
        """
        select jsonb_typeof(m.config #> '{pricing,base}') = 'object'
           and jsonb_typeof(m.config #> '{pricing,rules}') = 'array'
           and jsonb_typeof(m.config #> '{pricing,changes}') = 'array'
           and not ((m.config -> 'pricing') ?| array['overrides', 'multipliers'])
          from model m join studio_user u on u.id = m.owner_user_id
          where m.name = 'acceptance-stub' and u.username = 'kkstudio'
        """);
  }

  @Test
  void canvasTestSeedOverridesUploadExpiration() throws SQLException {
    assertProfile(
        "canvas-test",
        """
        select (config #>> '{storageMedia,uploadExpiresSeconds}')::integer = 900
          from system_setting where id = 1
        """);
  }

  private static void assertProfile(String profile, String probe) throws SQLException {
    String schema = "profile_" + profile.replace('-', '_');
    var result =
        Flyway.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration", "classpath:db/seed/" + profile)
            .schemas(schema)
            .validateMigrationNaming(true)
            .load()
            .migrate();
    assertEquals("1", result.targetSchemaVersion);
    assertEquals(2, result.migrationsExecuted, "V1 and the selected repeatable seed");

    try (Connection connection =
        DriverManager.getConnection(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
      connection.setSchema(schema);
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery(probe)) {
        assertTrue(rows.next(), "canonical seed row is missing for " + profile);
        assertTrue(rows.getBoolean(1), "seed contract failed for " + profile);
        assertFalse(rows.next(), "canonical seed row must be unique for " + profile);
      }
    }
  }
}
