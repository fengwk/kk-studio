package fun.fengwk.kkstudio.platform.harness.http;

import static fun.fengwk.kkstudio.platform.harness.HarnessTestIds.nextTestId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.model.ModelGroupConfigCodec;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRepository;
import fun.fengwk.kkstudio.platform.catalog.model.ModelRuntimeConfigParser;
import fun.fengwk.kkstudio.platform.catalog.model.ModelService;
import fun.fengwk.kkstudio.platform.catalog.provider.ProviderRepository;
import fun.fengwk.kkstudio.platform.catalog.support.AgentEditableSupport;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.harness.HarnessTestIds;
import fun.fengwk.kkstudio.platform.harness.access.HarnessThreadExecutionAccess.Target;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessBranchSettingsDTO;
import fun.fengwk.kkstudio.platform.harness.persistence.postgresql.PostgresSchemaSupport;
import fun.fengwk.kkstudio.platform.testing.PostgresSpaces;

import java.time.Instant;
import java.util.Optional;

class HarnessThreadSettingsQueryPostgresTest {
  private static final String MODEL_CONFIG =
      """
      {"limit":{"context":128000,"output":8192},
       "abilities":{"tools":true,"reasoning":true,"inputModalities":["TEXT"]},
       "defaultVariant":"default","variants":[{"id":"default","promptCacheRetention":"NONE"}]}
      """;

  @Test
  void offersOnlyOwnAndCurrentSpaceAgentsAndOnlyOwnModelChoices() throws Exception {
    try (var connection = PostgresSchemaSupport.newConnection()) {
      PostgresSchemaSupport.resetDatabase(connection);
      PostgresSchemaSupport.applyBaseline(connection);
      var dataSource = new SingleConnectionDataSource(connection, true);
      var sql = new JdbcTemplate(dataSource);
      var jdbc = JdbcClient.create(dataSource);
      Long actor = user(sql);
      Long peer = user(sql);
      Long space = nextTestId();
      Long environment = environment(sql, actor);
      Long ownModel = model(sql, actor);
      Long peerModel = model(sql, peer);
      Long owned = builtin(sql, actor, ownModel, "owned");
      Long shared = builtin(sql, peer, peerModel, "shared");
      builtin(sql, peer, peerModel, "unshared");
      Long local = local(sql, actor, environment, "local");
      local(sql, actor, environment(sql, actor), "wrong-host");

      var relations = mock(SpaceRelations.class);
      PostgresSpaces.insert(jdbc, space, "settings", actor);
      sql.update("insert into agent_share(agent_id, user_id) values (?, ?)", shared, actor);
      when(relations.sharedAgentIdsInSpace(space))
          .thenAnswer(
              call ->
                  sql.queryForList(
                      "select agent_id from agent_share where user_id = ?", Long.class, actor));
      when(relations.isActive(space)).thenReturn(true);
      when(relations.membership(space, actor)).thenReturn(Optional.of(SpaceRelations.Role.OWNER));
      var access =
          new SpaceAccess(
              relations,
              new StudioUserLock(jdbc),
              jdbc,
              new EnvironmentAccessQuery(jdbc),
              new AgentAccessQuery(jdbc));
      var json = JsonMapper.builder().build();
      var models =
          new ModelService(
              new ModelRepository(jdbc),
              new ProviderRepository(jdbc),
              new AgentEditableSupport(),
              new ModelRuntimeConfigParser(json),
              new ModelGroupConfigCodec(json),
              HarnessTestIds::nextTestId);
      var target = mock(Target.class);
      Long threadId = nextTestId();
      when(target.threadId()).thenReturn(threadId);
      when(target.actor()).thenReturn(actor);
      when(target.space()).thenReturn(space);
      when(target.requireCurrent()).thenReturn(new Placement(space, environment, "/target"));
      var thread =
          new ThreadState(
              threadId,
              nextTestId(),
              null,
              nextTestId(),
              "0".repeat(64),
              "main",
              threadId,
              null,
              ThreadKind.USER,
              null,
              ThreadExecutionControl.RUNNABLE,
              0,
              1,
              0,
              Instant.EPOCH,
              Instant.EPOCH);
      var branch = new HarnessBranchSettingsDTO();
      branch.setAgentId(local.toString());
      branch.setModelName("native-default");
      var threads = mock(HarnessThreadService.class);
      when(threads.getSettings(threadId))
          .thenReturn(
              new HarnessThreadService.PublicSettings(
                  new ThreadStatus(thread, ThreadRuntimeStatus.IDLE, null), branch));
      var query = new HarnessThreadSettingsQuery(threads, access, relations, models, jdbc);

      var settings = query.get(target);
      assertThat(settings.branchSettings().getModelName()).isEqualTo("native-default");
      assertThat(settings.agents())
          .containsExactly(
              new HarnessThreadSettingsQuery.AgentOption(local, "local", "local", true),
              new HarnessThreadSettingsQuery.AgentOption(owned, "owned", "builtin", true),
              new HarnessThreadSettingsQuery.AgentOption(shared, "shared", "builtin", false));
      assertThat(settings.builtinModels())
          .singleElement()
          .satisfies(
              model -> {
                assertThat(model.id()).isEqualTo(ownModel.toString());
                assertThat(model.variants()).containsExactly("default");
              });
      assertThat(settings.localModelCatalogUnavailableReason())
          .isEqualTo("LOCAL_MODEL_CATALOG_REQUIRES_WEB");
      assertThat(settings.truncated()).isFalse();

      sql.update("delete from agent_share where agent_id = ? and user_id = ?", shared, actor);
      assertThat(query.get(target).agents())
          .extracting(HarnessThreadSettingsQuery.AgentOption::name)
          .containsExactly("local", "owned");
      sql.update("update environment set deleted_at = current_timestamp where id = ?", environment);
      var unavailable = query.get(target);
      assertThat(unavailable.selectionUnavailableReason()).isEqualTo("ENVIRONMENT_UNAVAILABLE");
      assertThat(unavailable.agents()).isEmpty();
      assertThat(unavailable.builtinModels()).isEmpty();
    }
  }

  private static Long user(JdbcTemplate sql) {
    Long id = nextTestId();
    sql.update(
        "insert into user_account(id, username, password_hash, role) values (?, ?, 'test-hash', 'USER')",
        id,
        "user-" + id);
    return id;
  }

  private static Long environment(JdbcTemplate sql, Long actor) {
    Long id = nextTestId();
    sql.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        id,
        actor,
        "env-" + id);
    return id;
  }

  private static Long model(JdbcTemplate sql, Long actor) {
    Long provider = nextTestId();
    Long model = nextTestId();
    sql.update(
        "insert into provider(id, owner_user_id, name, kind) values (?, ?, 'test', 'openai')",
        provider,
        actor);
    sql.update(
        "insert into model(id, owner_user_id, name, kind, provider_id, upstream_model_id, config) values (?, ?, 'test', 'MODEL', ?, 'wire', ?::jsonb)",
        model,
        actor,
        provider,
        MODEL_CONFIG);
    return model;
  }

  private static Long builtin(JdbcTemplate sql, Long owner, Long model, String name) {
    Long id = nextTestId();
    sql.update(
        "insert into agent(id, owner_user_id, name, driver, default_model_id) values (?, ?, ?, 'builtin', ?)",
        id,
        owner,
        name,
        model);
    return id;
  }

  private static Long local(JdbcTemplate sql, Long owner, Long environment, String name) {
    Long id = nextTestId();
    sql.update(
        "insert into agent(id, owner_user_id, name, driver, environment_id, runtime) values (?, ?, ?, 'local', ?, 'pi')",
        id,
        owner,
        name,
        environment);
    return id;
  }
}
