package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * PostgreSQL checks for owner isolation, active references, archive filtering and safe projection.
 */
class AgentRepositoryIntegrationTest {
  private static JdbcClient jdbcClient;
  private static TransactionTemplate tx;
  private AgentRepository repository;
  private UUID owner;
  private UUID otherOwner;
  private UUID modelId;
  private UUID childId;

  @BeforeAll
  static void beforeAll() {
    SimpleDriverDataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbcClient = JdbcClient.create(dataSource);
    tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    repository = new AgentRepository(jdbcClient);
    owner = UUID.randomUUID();
    otherOwner = UUID.randomUUID();
    modelId = UUID.randomUUID();
    childId = UUID.randomUUID();
    insertUser(owner, "owner" + owner.toString().substring(0, 8));
    insertUser(otherOwner, "other" + otherOwner.toString().substring(0, 8));
    for (UUID environmentOwner : List.of(owner, otherOwner)) {
      jdbcClient
          .sql(
              "insert into environment(id,owner_user_id,name,daemon_config) values(:id,:id,'test-environment','{}'::jsonb)")
          .param("id", environmentOwner)
          .update();
    }
    UUID providerId = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into provider(id,owner_user_id,name,kind,config) values"
                + " (:id,:owner,'provider','openai','{}'::jsonb)")
        .param("id", providerId)
        .param("owner", owner)
        .update();
    jdbcClient
        .sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config) values"
                + " (:id,:owner,'default','MODEL',:provider,'wire-model','{}'::jsonb)")
        .param("id", modelId)
        .param("owner", owner)
        .param("provider", providerId)
        .update();
  }

  @Test
  void ownerReferencesArchiveAndProjectionAreScoped() {
    Agent child = local(childId, owner, "child");
    repository.create(child);
    UUID parentId = UUID.randomUUID();
    Agent parent =
        Agent.builder()
            .id(parentId)
            .ownerUserId(owner)
            .name("parent")
            .driver("builtin")
            .defaultModelId(modelId)
            .systemPrompt("prompt")
            .tools(List.of("read"))
            .skills(List.of("skill"))
            .subagentIds(List.of(childId))
            .version(0L)
            .build();
    repository.create(parent);

    assertThat(repository.getByName(owner, "PARENT").subagentIds()).containsExactly(childId);
    assertThat(repository.getByName(otherOwner, "parent")).isNull();
    assertThat(repository.lockReferences(owner, modelId, List.of(childId))).isTrue();
    assertThat(repository.lockReferences(otherOwner, modelId, List.of(childId))).isFalse();
    UUID foreignId = UUID.randomUUID();
    repository.create(local(foreignId, otherOwner, "foreign"));
    // The owner and ID must match as a pair, not as two independent sets.
    var keys =
        List.of(
            new AgentSharedProjection.Key(owner, parentId),
            new AgentSharedProjection.Key(owner, foreignId),
            new AgentSharedProjection.Key(otherOwner, foreignId),
            new AgentSharedProjection.Key(otherOwner, childId),
            new AgentSharedProjection.Key(owner, childId));
    var parentProjection =
        new AgentSharedProjection(owner, parentId, "parent", null, "builtin", null, null);
    var foreignProjection =
        new AgentSharedProjection(
            otherOwner, foreignId, "foreign", "foreign", "local", otherOwner, "pi");
    var childProjection =
        new AgentSharedProjection(owner, childId, "child", "child", "local", owner, "pi");
    assertThat(repository.sharedProjections(keys))
        .containsExactly(parentProjection, foreignProjection, childProjection);

    Boolean deleted = tx.execute(status -> repository.deleteOrSoftDelete(owner, parentId, 0L));
    assertThat(deleted).isTrue();
    assertThat(repository.listAll(owner)).extracting(Agent::name).containsExactly("child");
    assertThat(repository.sharedProjections(keys))
        .containsExactly(foreignProjection, childProjection);
    assertThat(repository.sharedProjections(List.of())).isEmpty();
  }

  private void insertUser(UUID id, String username) {
    jdbcClient
        .sql(
            "insert into studio_user(id,username,password_hash,role) values"
                + " (:id,:name,'test-hash','USER')")
        .param("id", id)
        .param("name", username)
        .update();
  }

  private static Agent local(UUID id, UUID owner, String name) {
    return Agent.builder()
        .id(id)
        .ownerUserId(owner)
        .name(name)
        .description(name)
        .driver("local")
        .environmentId(owner)
        .runtime("pi")
        .tools(List.of())
        .skills(List.of())
        .subagentIds(List.of())
        .launchArgs(List.of())
        .version(0L)
        .build();
  }
}
