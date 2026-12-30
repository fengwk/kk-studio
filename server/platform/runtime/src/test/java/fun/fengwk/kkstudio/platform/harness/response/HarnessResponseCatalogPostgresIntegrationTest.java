package fun.fengwk.kkstudio.platform.harness.response;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.Driver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.harness.response.HarnessResponseCatalog.BranchView;
import fun.fengwk.kkstudio.platform.harness.store.HarnessThreadTreeActorQuery;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** PostgreSQL display projection checks for live catalog names, deletion and disabled owners. */
class HarnessResponseCatalogPostgresIntegrationTest {

  private static final String MODEL_CONFIG =
      "{\"limit\":{\"context\":128000,\"output\":8192},"
          + "\"abilities\":{\"tools\":true,\"reasoning\":true,\"inputModalities\":[\"TEXT\"]},"
          + "\"defaultVariant\":\"default\","
          + "\"variants\":[{\"id\":\"default\",\"promptCacheRetention\":\"NONE\"}],"
          + "\"pricing\":{\"base\":{\"input\":\"0\",\"output\":\"0\",\"cacheRead\":\"0\","
          + "\"cacheWrite\":\"0\",\"cacheWriteByTtl\":{},\"reasoning\":null},\"rules\":[],\"changes\":[]}}";

  private static JdbcClient jdbc;
  private Long owner;
  private Long provider;
  private Long model;
  private Long agent;
  private HarnessResponseCatalog catalog;

  @BeforeAll
  static void beforeAll() {
    SimpleDriverDataSource dataSource =
        new SimpleDriverDataSource(
            new Driver(),
            PostgresSchemaSupport.POSTGRES.getJdbcUrl(),
            PostgresSchemaSupport.POSTGRES.getUsername(),
            PostgresSchemaSupport.POSTGRES.getPassword());
    jdbc = JdbcClient.create(dataSource);
  }

  @BeforeEach
  void setUp() throws SQLException {
    try (Connection conn = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(conn);
      PostgresSchemaSupport.applyBaseline(conn);
    }
    owner = nextTestId();
    insertUser(owner);
    provider = nextTestId();
    jdbc.sql(
            "insert into provider(id,owner_user_id,name,kind) values"
                + " (:id,:owner,:name,'openai')")
        .param("id", provider)
        .param("owner", owner)
        .param("name", "provider-" + provider.toString().substring(0, 8))
        .update();
    model = insertModel(owner, provider, "model-a", MODEL_CONFIG);
    agent = insertAgent(owner, "agent-a", "builtin", model, null);
    catalog =
        new HarnessResponseCatalog(
            new AgentAccessQuery(jdbc),
            new ModelRepository(jdbc),
            new HarnessThreadTreeActorQuery(jdbc),
            new ModelRuntimeConfigParser(JsonMapper.builder().build()),
            new DriverRegistry());
  }

  @Test
  void followsRenameDisablesOwnerWithoutHidingAndClearsDeletedAgent() {
    BranchSettings branch = new BranchSettings(agent, null);
    HarnessResponseCatalog.Lookup initial = lookup(branch);
    assertEquals("agent-a", initial.agentName(agent));
    assertEquals(
        new BranchView("builtin", "model-a", "default", null, 128000), initial.branch(branch));

    jdbc.sql("update agent set name=:name where id=:id")
        .param("name", "agent-renamed")
        .param("id", agent)
        .update();
    jdbc.sql("update model set name=:name where id=:id")
        .param("name", "model-renamed")
        .param("id", model)
        .update();
    HarnessResponseCatalog.Lookup renamed = lookup(branch);
    assertEquals("agent-renamed", renamed.agentName(agent));
    BranchView renamedView = new BranchView("builtin", "model-renamed", "default", null, 128000);
    assertEquals(renamedView, renamed.branch(branch));

    jdbc.sql("update studio_user set disabled_at=current_timestamp where id=:id")
        .param("id", owner)
        .update();
    HarnessResponseCatalog.Lookup disabledOwner = lookup(branch);
    assertEquals("agent-renamed", disabledOwner.agentName(agent));
    assertEquals(renamedView, disabledOwner.branch(branch));

    jdbc.sql("update agent set deleted_at=current_timestamp,default_model_id=null where id=:id")
        .param("id", agent)
        .update();
    HarnessResponseCatalog.Lookup deletedAgent = lookup(branch);
    assertNull(deletedAgent.agentName(agent));
    assertEquals(new BranchView(null, null, null, null, null), deletedAgent.branch(branch));
  }

  @Test
  void clearsDeletedModelAndReadsLocalAgentModelAndEffort() {
    Long deletedModel = insertModel(owner, provider, "deleted-model", MODEL_CONFIG);
    BranchSettings override =
        new BranchSettings(agent, BuiltinExecution.of(deletedModel, "default"));
    assertEquals(
        new BranchView("builtin", "deleted-model", "default", "deleted-model", 128000),
        lookup(override).branch(override));
    jdbc.sql("delete from model where id=:id").param("id", deletedModel).update();
    assertEquals(
        new BranchView("builtin", null, "default", null, null), lookup(override).branch(override));

    Long environment = insertEnvironment(owner, "local-env");
    Long localAgent = insertLocalAgent(owner, environment, "local-agent", "pi", "claude", "high");
    BranchSettings localBranch = new BranchSettings(localAgent, null);
    HarnessResponseCatalog.Lookup local = lookup(localBranch);
    assertEquals("local-agent", local.agentName(localAgent));
    assertEquals(new BranchView("local", "claude", "high", null, null), local.branch(localBranch));
  }

  @Test
  void limitsAGroupByItsSmallestMemberContext() {
    Long small =
        insertModel(
            owner,
            provider,
            "small-model",
            MODEL_CONFIG.replace("\"context\":128000", "\"context\":64000"));
    Long group = nextTestId();
    jdbc.sql(
            "insert into model(id,owner_user_id,name,kind,config) values"
                + " (:id,:owner,'group-a','GROUP','{\"fallbackStatusCodes\":[],\"cooldownSeconds\":0}')")
        .param("id", group)
        .param("owner", owner)
        .update();
    int position = 0;
    for (Long member : List.of(model, small)) {
      jdbc.sql(
              "insert into model_group_member(group_model_id,position,owner_user_id,member_model_id,variant)"
                  + " values (:group,:position,:owner,:member,'default')")
          .param("group", group)
          .param("position", position++)
          .param("owner", owner)
          .param("member", member)
          .update();
    }
    BranchSettings override = new BranchSettings(agent, BuiltinExecution.of(group, null));

    assertEquals(
        new BranchView("builtin", "group-a", null, "group-a", 64000),
        lookup(override).branch(override));
  }

  private HarnessResponseCatalog.Lookup lookup(BranchSettings branch) {
    return catalog.lookup(List.of(branch), List.of(), List.of());
  }

  private void insertUser(Long id) {
    jdbc.sql(
            "insert into studio_user(id,username,password_hash,role) values"
                + " (:id,:name,'test-hash','USER')")
        .param("id", id)
        .param("name", "user" + id.toString().substring(0, 8))
        .update();
  }

  private Long insertEnvironment(Long ownerId, String name) {
    Long id = nextTestId();
    jdbc.sql(
            "insert into environment(id,owner_user_id,name,config) values"
                + " (:id,:owner,:name,'{}'::jsonb)")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .update();
    return id;
  }

  private Long insertModel(Long ownerId, Long providerId, String name, String config) {
    Long id = nextTestId();
    jdbc.sql(
            "insert into model(id,owner_user_id,name,kind,provider_id,upstream_model_id,config)"
                + " values (:id,:owner,:name,'MODEL',:provider,'wire',cast(:config as jsonb))")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .param("provider", providerId)
        .param("config", config)
        .update();
    return id;
  }

  private Long insertAgent(
      Long ownerId, String name, String driver, Long defaultModelId, String variant) {
    Long id = nextTestId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,default_model_id,variant)"
                + " values (:id,:owner,:name,:driver,:model,:variant)")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .param("driver", driver)
        .param("model", defaultModelId)
        .param("variant", variant)
        .update();
    return id;
  }

  private Long insertLocalAgent(
      Long ownerId,
      Long environmentId,
      String name,
      String runtime,
      String runtimeModel,
      String effort) {
    Long id = nextTestId();
    jdbc.sql(
            "insert into agent(id,owner_user_id,name,driver,environment_id,runtime,runtime_model,effort)"
                + " values (:id,:owner,:name,'local',:env,:runtime,:runtimeModel,:effort)")
        .param("id", id)
        .param("owner", ownerId)
        .param("name", name)
        .param("env", environmentId)
        .param("runtime", runtime)
        .param("runtimeModel", runtimeModel)
        .param("effort", effort)
        .update();
    return id;
  }
}
