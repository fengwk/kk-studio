package fun.fengwk.kkstudio.platform.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** PostgreSQL-backed owner-scoped environment reads and stable ordering. */
class EnvironmentRepositoryIntegrationTest {

  private static JdbcClient jdbcClient;
  private EnvironmentRepository repository;
  private UUID owner;

  @BeforeAll
  static void beforeAll() {
    DataSource dataSource =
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
    repository = new EnvironmentRepository(jdbcClient, mock(EnvironmentChangeNotifier.class));
    owner = insertOwner("environment-owner");
  }

  /** Name, registration-hash and id reads return authoritative data scoped to the inserted row. */
  @Test
  void readPathsReturnAuthoritativeRows() {
    UUID alpha = insert("alpha", "token-alpha");
    UUID beta = insert("beta", "token-beta");

    assertThat(repository.getById(alpha).getName()).isEqualTo("alpha");
    assertThat(repository.getById(alpha).getDaemonConfig().getStudioUrl())
        .isEqualTo("https://studio.example.com");
    assertThat(repository.getByName("beta").getId()).isEqualTo(beta);
    assertThat(
            repository.getByRegistrationTokenHash(RegistrationTokens.hash("token-alpha")).getId())
        .isEqualTo(alpha);
    assertThat(repository.findOwned(owner, beta, true).getName()).isEqualTo("beta");
    assertThat(repository.findOwned(UUID.randomUUID(), alpha, false)).isNull();
    assertThat(repository.listAll())
        .extracting(Environment::getName)
        .containsExactly("alpha", "beta");
  }

  /** Owner lists order by updated_at descending, then id for deterministic ties. */
  @Test
  void listNewestFirstOrdersByUpdatedAt() {
    UUID alpha = insert("alpha", "token-alpha");
    insert("beta", "token-beta");
    jdbcClient
        .sql("update environment set updated_at = updated_at - interval '1 hour' where id = :id")
        .param("id", alpha)
        .update();

    assertThat(repository.listNewestFirst(owner))
        .extracting(Environment::getName)
        .containsExactly("beta", "alpha");
  }

  private UUID insertOwner(String username) {
    UUID id = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into studio_user(id, username, password_hash, role) values (:id, :username, 'test', 'USER')")
        .param("id", id)
        .param("username", username)
        .update();
    return id;
  }

  private UUID insert(String name, String token) {
    UUID id = UUID.randomUUID();
    int inserted =
        jdbcClient
            .sql(
                """
        insert into environment (id, owner_user_id, name, note, registration_token_hash,
          daemon_config, created_at, updated_at, version)
        values (:id, :owner, :name, null, :hash,
          '{"studioUrl":"https://studio.example.com"}'::jsonb,
          current_timestamp, current_timestamp, 0)
        """)
            .param("id", id)
            .param("owner", owner)
            .param("name", name)
            .param("hash", RegistrationTokens.hash(token))
            .update();
    assertTrue(inserted == 1);
    return id;
  }
}
