package fun.fengwk.kkstudio.platform.environment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.account.TestIds;
import fun.fengwk.kkstudio.platform.environment.config.DaemonConfigCodec;
import fun.fengwk.kkstudio.platform.environment.registry.EnvironmentChangeNotifier;
import fun.fengwk.kkstudio.platform.environment.registry.RegistrationTokens;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import javax.sql.DataSource;

import java.sql.Connection;
import java.sql.SQLException;

/** PostgreSQL-backed environment reads, persisted registration digests, and stable ordering. */
class EnvironmentRepositoryIntegrationTest {

  private static JdbcClient jdbcClient;
  private static DataSource dataSource;
  private EnvironmentRepository repository;
  private Long owner;

  @BeforeAll
  static void beforeAll() {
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
    repository = new EnvironmentRepository(jdbcClient, mock(EnvironmentChangeNotifier.class));
    owner = insertOwner("environment-owner");
  }

  /** Id and owner-scoped reads return authoritative rows with persisted registration digests. */
  @Test
  void readPathsReturnAuthoritativeRows() {
    Long alpha = insert("alpha", "token-alpha");
    Long beta = insert("beta", "token-beta");

    assertThat(repository.getById(alpha).getName()).isEqualTo("alpha");
    assertThat(repository.getById(alpha).isRelayOnly()).isFalse();
    assertThat(DaemonConfigCodec.read(repository.getById(alpha).getConfigJson()).getProxyUrl())
        .isEqualTo("http://127.0.0.1:7890");
    assertThat(repository.getById(alpha).getRegistrationTokenHash())
        .isEqualTo(RegistrationTokens.hash("token-alpha"));
    assertThat(repository.findOwned(owner, beta, true).getName()).isEqualTo("beta");
    assertThat(repository.findOwned(TestIds.next(), alpha, false)).isNull();
  }

  /** Relay-only policy survives PostgreSQL persistence and owner-scoped reads. */
  @Test
  void readRelayOnlyPolicy() {
    Long environmentId = insert("relay-only", "token-relay-only");
    jdbcClient
        .sql("update environment set relay_only = true where id = :id")
        .param("id", environmentId)
        .update();

    assertThat(repository.getById(environmentId).isRelayOnly()).isTrue();
    assertThat(repository.findOwned(owner, environmentId, false).isRelayOnly()).isTrue();
  }

  /** Repository updates persist relay-only policy in the owner-scoped configuration row. */
  @Test
  void updateRelayOnlyPolicy() {
    Long environmentId = insert("relay-only-update", "token-relay-only-update");
    Environment environment = repository.getById(environmentId);
    environment.setRelayOnly(true);

    Boolean updated =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource))
            .execute(status -> repository.updateById(environment, 0));

    assertThat(updated).isTrue();
    assertThat(repository.getById(environmentId).isRelayOnly()).isTrue();
  }

  /** Owner lists order by updated_at descending, then id for deterministic ties. */
  @Test
  void listNewestFirstOrdersByUpdatedAt() {
    Long alpha = insert("alpha", "token-alpha");
    insert("beta", "token-beta");
    jdbcClient
        .sql("update environment set updated_at = updated_at - interval '1 hour' where id = :id")
        .param("id", alpha)
        .update();

    assertThat(repository.listNewestFirst(owner))
        .extracting(Environment::getName)
        .containsExactly("beta", "alpha");
  }

  private Long insertOwner(String username) {
    Long id = TestIds.next();
    jdbcClient
        .sql(
            "insert into user_account(id, username, password_hash, role) values (:id, :username, 'test', 'USER')")
        .param("id", id)
        .param("username", username)
        .update();
    return id;
  }

  private Long insert(String name, String token) {
    Long id = TestIds.next();
    int inserted =
        jdbcClient
            .sql(
                """
        insert into environment (id, owner_user_id, name, description, registration_token_hash,
          config, created_at, updated_at, version)
        values (:id, :owner, :name, null, :hash,
          '{"proxyUrl":"http://127.0.0.1:7890"}'::jsonb,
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
