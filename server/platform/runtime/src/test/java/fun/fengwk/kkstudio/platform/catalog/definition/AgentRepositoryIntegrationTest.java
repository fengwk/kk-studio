package fun.fengwk.kkstudio.platform.catalog.definition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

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
              "insert into environment(id,owner_user_id,name,config) values(:id,:id,'test-environment','{}'::jsonb)")
          .param("id", environmentOwner)
          .update();
    }
    UUID providerId = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into provider(id,owner_user_id,name,kind) values"
                + " (:id,:owner,'provider','openai')")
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
            .subagentIds(List.of(childId))
            .version(0L)
            .build();
    repository.create(parent);

    assertThat(
            repository.getByReference(owner, new AgentNameReference("PARENT", null)).subagentIds())
        .containsExactly(childId);
    assertThat(repository.getByReference(otherOwner, new AgentNameReference("parent", null)))
        .isNull();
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
        new AgentSharedProjection(
            owner, parentId, "parent", null, "builtin", null, null, null, null);
    var foreignProjection =
        new AgentSharedProjection(
            otherOwner,
            foreignId,
            "foreign",
            "foreign",
            "local",
            otherOwner,
            "pi",
            "test-environment",
            null);
    var childProjection =
        new AgentSharedProjection(
            owner, childId, "child", "child", "local", owner, "pi", "test-environment", null);
    assertThat(repository.sharedProjections(keys))
        .containsExactly(parentProjection, foreignProjection, childProjection);

    Boolean deleted = tx.execute(status -> repository.deleteOrSoftDelete(owner, parentId, 0L));
    assertThat(deleted).isTrue();
    assertThat(repository.listAll(owner)).extracting(Agent::name).containsExactly("child");
    assertThat(repository.sharedProjections(keys))
        .containsExactly(foreignProjection, childProjection);
    assertThat(repository.sharedProjections(List.of())).isEmpty();
  }

  @Test
  void namesAreUniqueWithinEnvironmentAndReleasedOnDeletion() {
    UUID secondEnvironment = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into environment(id,owner_user_id,name,config) values(:id,:owner,'second','{}'::jsonb)")
        .param("id", secondEnvironment)
        .param("owner", owner)
        .update();
    UUID first = insertNamedAgent(owner, "Pi");
    assertThatThrownBy(() -> insertNamedAgent(owner, "PI"))
        .isInstanceOf(DuplicateKeyException.class);
    UUID second = insertNamedAgent(secondEnvironment, "pi");
    insertNamedAgent(null, "pi");
    assertThatThrownBy(() -> insertNamedAgent(null, "PI"))
        .isInstanceOf(DuplicateKeyException.class);
    assertThatThrownBy(
            () ->
                jdbcClient
                    .sql("update agent set environment_id=:env where id=:id")
                    .param("env", owner)
                    .param("id", second)
                    .update())
        .isInstanceOf(DuplicateKeyException.class);
    jdbcClient
        .sql("update agent set deleted_at=current_timestamp where id=:id")
        .param("id", first)
        .update();
    assertThat(insertNamedAgent(owner, "pi")).isNotNull();
  }

  @Test
  void configColumnsRoundTripAndSoftDeletionRetainsShape() {
    Agent builtin =
        Agent.builder()
            .id(UUID.randomUUID())
            .ownerUserId(owner)
            .name("configured-builtin")
            .driver("builtin")
            .defaultModelId(modelId)
            .systemPrompt("prompt")
            .variant("default")
            .tools(List.of("read", "shell"))
            .useProjectSkills(true)
            .version(0L)
            .build();
    repository.create(builtin);
    Agent builtinRead = repository.getById(owner, builtin.id());
    assertThat(builtinRead.variant()).isEqualTo("default");
    assertThat(builtinRead.tools()).containsExactly("read", "shell");
    assertThat(builtinRead.useProjectSkills()).isTrue();
    assertThat(builtinRead.runtime()).isNull();
    assertThat(builtinRead.model()).isNull();
    assertThat(builtinRead.effort()).isNull();
    assertThat(builtinRead.nativeAgent()).isNull();
    assertThat(builtinRead.launchArgs()).isEmpty();

    Agent local =
        local(UUID.randomUUID(), owner, "configured-local").toBuilder()
            .model("sonnet")
            .effort("high")
            .nativeAgent("general-purpose")
            .launchArgs(List.of("--verbose", "--verbose"))
            .useProjectSkills(true)
            .build();
    repository.create(local);
    Agent localRead = repository.getById(owner, local.id());
    assertThat(localRead.variant()).isNull();
    assertThat(localRead.tools()).isEmpty();
    assertThat(localRead.useProjectSkills()).isTrue();
    assertThat(localRead.runtime()).isEqualTo("pi");
    assertThat(localRead.model()).isEqualTo("sonnet");
    assertThat(localRead.effort()).isEqualTo("high");
    assertThat(localRead.nativeAgent()).isEqualTo("general-purpose");
    assertThat(localRead.launchArgs()).containsExactly("--verbose", "--verbose");

    jdbcClient
        .sql(
            "update agent set deleted_at=current_timestamp,default_model_id=null,version=version+1 where id=:id")
        .param("id", builtin.id())
        .update();
    jdbcClient
        .sql("update agent set deleted_at=current_timestamp,version=version+1 where id=:id")
        .param("id", local.id())
        .update();
    assertThat(repository.getById(owner, builtin.id()).variant()).isEqualTo("default");
    assertThat(repository.getById(owner, local.id()).runtime()).isEqualTo("pi");
  }

  @Test
  void concurrentCreationAdmitsExactlyOneName() throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var attempts = new ArrayList<Future<Boolean>>();
      for (int i = 0; i < 2; i++) {
        attempts.add(
            executor.submit(
                () -> {
                  start.await();
                  try {
                    insertNamedAgent(owner, "pi");
                    return true;
                  } catch (DuplicateKeyException expected) {
                    return false;
                  }
                }));
      }
      start.countDown();
      int successes = 0;
      for (var attempt : attempts) {
        if (attempt.get()) {
          successes++;
        }
      }
      assertThat(successes).isEqualTo(1);
    }
  }

  private UUID insertNamedAgent(UUID environment, String name) {
    UUID id = UUID.randomUUID();
    jdbcClient
        .sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,default_model_id,runtime) values(:id,:owner,:name,:driver,:env,:model,:runtime)")
        .param("id", id)
        .param("owner", owner)
        .param("name", name)
        .param("driver", environment == null ? "builtin" : "local")
        .param("env", environment, Types.OTHER)
        .param("model", environment == null ? modelId : null, Types.OTHER)
        .param("runtime", environment == null ? null : "pi", Types.VARCHAR)
        .update();
    return id;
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
        .subagentIds(List.of())
        .launchArgs(List.of())
        .version(0L)
        .build();
  }
}
