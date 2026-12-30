package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.threadState;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;

import javax.sql.DataSource;

import java.util.List;
import java.util.UUID;

public final class LocalTurnStoreTestSupport {
  private LocalTurnStoreTestSupport() {}

  public static void seedEnvironment(Long id) {
    PostgresqlHarnessStoreFixture.seedEnvironment(id);
  }

  public static void connectEnvironment(
      EnvironmentId environment, UUID node, UUID daemon, UUID generation) {
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into environment_connection (environment_id, cluster_node_id, lease_token, daemon_instance_id, route_generation, daemon_public_key, status, last_seen_at, lease_until) values (?, ?, gen_random_uuid(), ?, ?, decode(repeat('01', 32), 'hex'), 'READY', statement_timestamp(), statement_timestamp() + interval '1 hour') on conflict (environment_id) do update set cluster_node_id = excluded.cluster_node_id",
            environment.value(),
            node,
            daemon,
            generation);
  }

  public static JdbcTemplate jdbc() {
    return new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
  }

  public static HarnessStore resetStore() {
    PostgresqlHarnessStoreFixture.reset();
    return createStore(PostgresqlHarnessStoreFixture.dataSource());
  }

  public static HarnessStore createStore(DataSource dataSource) {
    return new PostgresqlBuiltinHarnessStore(
        dataSource,
        new DataSourceTransactionManager(dataSource),
        PostgresqlHarnessStoreFixture.idGenerator(),
        PostgresqlHarnessStoreFixture.notificationBus(dataSource),
        List.of(PostgresqlLocalTurnStorage.factory()));
  }

  public static Seed seedLocalTurn(HarnessStore store, EnvironmentId env, Long runId) {
    return seedLocalTurn(store, env, runId, localPreparation(env));
  }

  public static String localPreparation(EnvironmentId env) {
    return "{\"local\":{\"environmentId\":\""
        + env.value()
        + "\",\"runtimeVersion\":\"test\",\"platformPrompt\":\"fixture reminder\",\"skillsPrompt\":\"\",\"runtimeCapabilities\":{\"answer\":false,\"steer\":\"supported\",\"compact\":true,\"nativeAgent\":false},\"settings\":{\"runtime\":\"claude\",\"model\":null,\"effort\":null,\"nativeAgent\":null,\"launchArgs\":[]}}}";
  }

  public static final ExecutionSelection LOCAL_EXECUTION =
      new ExecutionSelection("local", "{\"runtime\":\"claude\"}");

  public static Seed seedLocalTurn(
      HarnessStore store, EnvironmentId env, Long runId, String preparationJson) {
    return seedLocalTurn(store, env, runId, preparationJson, UUID.randomUUID());
  }

  public static Seed seedLocalTurn(
      HarnessStore store, EnvironmentId env, Long runId, String preparationJson, Long controlId) {
    return seedLocalTurn(
        store,
        env,
        runId,
        preparationJson,
        controlId,
        LocalAgentDriver.configHash(preparationJson, LOCAL_EXECUTION));
  }

  public static Seed seedLocalTurn(
      HarnessStore store,
      EnvironmentId env,
      Long runId,
      String preparationJson,
      Long controlId,
      String configHash) {
    if (runId.equals(controlId)) {
      throw new IllegalArgumentException("runId and controlId must differ");
    }
    var plan =
        new LocalTurnPlan(
            "claude",
            "",
            "",
            "",
            List.of(),
            "/fixture",
            "",
            "",
            "",
            List.of(new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, "fixture")),
            false);
    Long actor = nextFixtureId();
    Long agent = nextFixtureId();
    var settings =
        new BranchSettings(agent, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        actor,
        actor.toString().replace("-", ""));
    Long agentEnvironment = nextFixtureId();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, 'fixture', '{}'::jsonb)",
        agentEnvironment,
        actor);
    jdbc.update(
        "insert into agent(id, owner_user_id, name, driver, environment_id, runtime) values (?, ?, 'fixture', 'local', ?, 'claude')",
        agent,
        actor,
        agentEnvironment);
    Long environmentOwner =
        jdbc.queryForObject(
            "select owner_user_id from environment where id = ?", Long.class, env.value());
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long threadId = tx.nextId();
          Long root = tx.nextId();
          Long start = tx.nextId();
          Long input = tx.nextId();
          var identity =
              new TurnIdentity(
                  controlId,
                  actor,
                  TestIds.id(999),
                  new TurnIdentity.AgentRef(agent, actor, "local"),
                  new TurnIdentity.Placement(env.value(), environmentOwner, "/fixture"),
                  List.of(),
                  0);
          tx.sessions().insert(session(sessionId));
          tx.entries()
              .insert(new Entry(root, sessionId, null, new RootPayload(settings), tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      sessionId,
                      root,
                      new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity),
                      tx.now()));
          tx.entries().insert(new Entry(input, sessionId, start, userMessagePayload(), tx.now()));
          tx.threads().insert(threadState(threadId, sessionId, input, 1, 0, tx.now(), tx.now()));
          privateStore(tx)
              .bind(
                  new LocalExecutionStore.Binding(
                      threadId,
                      sessionId,
                      actor,
                      agent,
                      env.value(),
                      "/fixture",
                      preparationJson,
                      configHash,
                      null,
                      null));
          privateStore(tx)
              .insert(
                  new LocalExecutionStore.Execution(
                      runId,
                      sessionId,
                      threadId,
                      start,
                      env.value(),
                      HarnessJson.STRICT_DECIMAL.valueToTree(plan).toString(),
                      "{}",
                      null,
                      null,
                      false,
                      null,
                      0,
                      null,
                      null,
                      null,
                      null));
          tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, runId), env);
          return new Seed(threadId, start, input, actor, controlId);
        });
  }

  public static LocalExecutionStore privateStore(HarnessStore.Transaction tx) {
    return tx.driverStorage(LocalAgentDriver.ID, LocalExecutionStore.class);
  }

  /**
   * Seeds a pre-model native launch whose anchor is an independent NATIVE_LAUNCH fact, not an open
   * TURN_START.
   */
  public static Seed seedLocalLaunch(HarnessStore store, EnvironmentId env, Long runId) {
    Long controlId = nextFixtureId();
    var plan =
        new LocalTurnPlan(
            "claude",
            "",
            "",
            "",
            List.of(),
            "/fixture",
            "",
            "",
            "",
            List.of(new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, "fixture")),
            false);
    String preparationJson = localPreparation(env);
    String configHash = LocalAgentDriver.configHash(preparationJson, LOCAL_EXECUTION);
    Long actor = nextFixtureId();
    Long agent = nextFixtureId();
    var settings =
        new BranchSettings(agent, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        "insert into studio_user(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        actor,
        actor.toString().replace("-", ""));
    Long agentEnvironment = nextFixtureId();
    jdbc.update(
        "insert into environment(id, owner_user_id, name, config) values (?, ?, 'fixture', '{}'::jsonb)",
        agentEnvironment,
        actor);
    jdbc.update(
        "insert into agent(id, owner_user_id, name, driver, environment_id, runtime) values (?, ?, 'fixture', 'local', ?, 'claude')",
        agent,
        actor,
        agentEnvironment);
    Long environmentOwner =
        jdbc.queryForObject(
            "select owner_user_id from environment where id = ?", Long.class, env.value());
    return store.transaction(
        tx -> {
          Long sessionId = tx.nextId();
          Long threadId = tx.nextId();
          Long root = tx.nextId();
          Long start = tx.nextId();
          var identity =
              new TurnIdentity(
                  controlId,
                  actor,
                  TestIds.id(999),
                  new TurnIdentity.AgentRef(agent, actor, "local"),
                  new TurnIdentity.Placement(env.value(), environmentOwner, "/fixture"),
                  List.of(),
                  0);
          tx.sessions().insert(session(sessionId));
          tx.entries()
              .insert(new Entry(root, sessionId, null, new RootPayload(settings), tx.now()));
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      sessionId,
                      root,
                      NativeLaunchPayload.execution(
                          identity,
                          settings,
                          threadId,
                          List.of(((MessagePayload) userMessagePayload()).message())),
                      tx.now()));
          tx.threads().insert(threadState(threadId, sessionId, start, 1, 0, tx.now(), tx.now()));
          privateStore(tx)
              .bind(
                  new LocalExecutionStore.Binding(
                      threadId,
                      sessionId,
                      actor,
                      agent,
                      env.value(),
                      "/fixture",
                      preparationJson,
                      configHash,
                      null,
                      null));
          privateStore(tx)
              .insert(
                  new LocalExecutionStore.Execution(
                      runId,
                      sessionId,
                      threadId,
                      start,
                      env.value(),
                      HarnessJson.STRICT_DECIMAL.valueToTree(plan).toString(),
                      "{}",
                      null,
                      null,
                      false,
                      null,
                      0,
                      null,
                      null,
                      null,
                      null));
          tx.work().request(new WorkTarget(LocalTurnWorker.TYPE, runId), env);
          return new Seed(threadId, start, start, actor, controlId);
        });
  }

  public static void setNativeSessionId(
      HarnessStore.Transaction tx, Long runId, String nativeSessionId) {
    ((PostgresqlHarnessTransaction) tx)
        .updateJdbc(
            "update local_execution set native_session_id = ? where id = ?",
            nativeSessionId,
            runId);
  }

  public record Seed(Long threadId, Long start, Long input, Long actor, Long controlId) {}
}
