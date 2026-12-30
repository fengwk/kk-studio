package fun.fengwk.kkstudio.studio;

import static fun.fengwk.kkstudio.studio.ChatSpaceTestIds.nextId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.common.json.JsonValues;
import fun.fengwk.kkstudio.common.notification.NotificationBus;
import fun.fengwk.kkstudio.common.schema.InputSchema;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolApprovalDecision;
import fun.fengwk.kkstudio.harness.api.tool.ToolBinding;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocation;
import fun.fengwk.kkstudio.harness.api.tool.ToolInvocationStatus;
import fun.fengwk.kkstudio.harness.builtin.driver.BuiltinAgentDriver;
import fun.fengwk.kkstudio.harness.builtin.port.BuiltinExecution;
import fun.fengwk.kkstudio.harness.builtin.processor.ModelProcessor;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.local.LocalAgentDriver;
import fun.fengwk.kkstudio.harness.local.LocalExecutionStore;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan;
import fun.fengwk.kkstudio.harness.local.LocalTurnWorker;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.ImageInputTier;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.driver.HistoryPayloadMapper;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.tool.AgentToolDefinition;
import fun.fengwk.kkstudio.harness.tool.EnvironmentSupport;
import fun.fengwk.kkstudio.harness.tool.ToolCall;
import fun.fengwk.kkstudio.harness.tool.ToolDescriptor;
import fun.fengwk.kkstudio.harness.tool.ToolSideEffect;
import fun.fengwk.kkstudio.harness.tool.ToolVisibility;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareRepository;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionCall;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionIdentity;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionResult;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentService;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareRepository;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessExecutionLookup;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessTurnAuthorization;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.builtin.store.PostgresqlBuiltinHarnessStore;
import fun.fengwk.kkstudio.platform.harness.local.LocalInteractionService;
import fun.fengwk.kkstudio.platform.harness.local.LocalPendingInteractionQuery;
import fun.fengwk.kkstudio.platform.harness.local.PostgresqlLocalTurnStorage;
import fun.fengwk.kkstudio.platform.harness.store.HarnessInteractionTargets;
import fun.fengwk.kkstudio.platform.interaction.ExecutionInteractionService;
import fun.fengwk.kkstudio.platform.notification.PostgresNotificationBus;
import fun.fengwk.kkstudio.platform.orchestration.ExecutionOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * CLI uses actual Web services, product locks and durable Harness state, without invoking models.
 */
@Testcontainers
class ExecutionInteractionPostgresTest {
  @Container
  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

  private static final Long OWNER = 1L;
  private static final String CWD = "/interaction-fixture";
  private static final String ANSWERS = "{\"answers\":[[\"stable\"]]}";

  private static AnnotationConfigApplicationContext context;
  private static HarnessRuntime runtime;
  private static HarnessStore store;
  private static JdbcTemplate jdbc;
  private static ExecutionLookup executions;
  private static ExecutionOperations operations;
  private static ExecutionInteractionService interactions;

  @Configuration(proxyBeanMethods = false)
  @EnableTransactionManagement
  static class Transactions {}

  @BeforeAll
  static void wire() {
    var dataSource =
        new DriverManagerDataSource(
            POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    Flyway.configure()
        .dataSource(dataSource)
        .locations("classpath:db/migration", "classpath:db/seed/fixture")
        .load()
        .migrate();
    jdbc = new JdbcTemplate(dataSource);
    var manager = new JdbcTransactionManager(dataSource);
    var notifications =
        new PostgresNotificationBus(
            jdbc, Set.of(), () -> Duration.ofSeconds(1), () -> Duration.ofSeconds(1));
    store =
        new PostgresqlBuiltinHarnessStore(
            dataSource,
            manager,
            ChatSpaceTestIds::nextId,
            notifications,
            List.of(PostgresqlLocalTurnStorage.factory()));
    var drivers =
        new DriverRegistry(
            new BuiltinAgentDriver(
                (thread, session, path, preparation) -> {
                  throw new AssertionError("no model resolution in an interaction");
                },
                mock(ModelProcessor.class)),
            new LocalAgentDriver(mock(LocalTurnWorker.class)));
    runtime = new HarnessRuntime(store, drivers, () -> new CompactionConfig(1024));
    context = new AnnotationConfigApplicationContext();
    context.registerBean(NotificationBus.class, () -> notifications);
    context.register(
        AgentShareService.class,
        AgentShareRepository.class,
        EnvironmentShareService.class,
        EnvironmentShareRepository.class,
        Transactions.class,
        ExecutionOperations.class,
        HarnessExecutionLookup.class,
        HarnessInteractionTargets.class,
        HarnessTurnAuthorization.class,
        HarnessVisibility.class,
        HarnessPlacementQuery.class,
        SpaceAccess.class,
        StudioUserLock.class,
        AgentAccessQuery.class,
        EnvironmentAccessQuery.class,
        ChatSpaceJdbcRelations.class,
        ChatSpaceThreadWorkspaces.class,
        LocalPendingInteractionQuery.class,
        LocalInteractionService.class);
    context.scan("fun.fengwk.kkstudio.platform.interaction");
    context.registerBean(PlatformTransactionManager.class, () -> manager);
    context.registerBean(JdbcTemplate.class, () -> jdbc);
    context.registerBean(JdbcClient.class, () -> JdbcClient.create(jdbc));
    context.registerBean(HarnessStore.class, () -> store);
    context.registerBean(HarnessRuntime.class, () -> runtime);
    context.registerBean(ObjectMapper.class, () -> HarnessJson.STRICT_DECIMAL);
    // The CLI list reads only human interactions; environment lease queries are not part of it.
    context.registerBean(EnvironmentService.class, () -> mock(EnvironmentService.class));
    context.refresh();
    executions = context.getBean(ExecutionLookup.class);
    operations = context.getBean(ExecutionOperations.class);
    interactions = context.getBean(ExecutionInteractionService.class);
  }

  @AfterAll
  static void close() {
    if (context != null) {
      context.close();
    }
  }

  @Test
  void actsAsTheRealUserAndNeverAsTheAgentsOwnerOrOnItsOwnAgent() {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var anotherTurnOfSameAgent = localTurn(fixture, fixture.agent(), fixture.actor());
    var foreign = builtinWait(fixture, OWNER, false);
    Long other = nextId();
    addSpace(other, fixture.actor());
    var question =
        builtinWait(
            new Fixture(fixture.actor(), other, fixture.env(), fixture.builtin(), fixture.agent()),
            fixture.actor(),
            true);
    var key = UUID.randomUUID();

    assertTrue(ok(call(fixture, source, "thread.interactions", List.of())).path("items").isEmpty());
    for (var self : List.of(source, anotherTurnOfSameAgent)) {
      forbidden(write(fixture, source, "thread.approve", self.root(), self.approval(), key));
      forbidden(write(fixture, source, "thread.decline", self.root(), self.question(), key));
    }
    forbidden(write(fixture, source, "thread.deny", foreign.root(), foreign.interaction(), key));
    forbidden(
        write(
            fixture,
            source,
            "thread.answer",
            foreign.root(),
            question.interaction(),
            key,
            "--answers",
            ANSWERS));
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool(foreign).status());

    var list =
        ok(call(fixture, source, "thread.interactions", List.of(question.root().toString())));
    assertEquals(
        question.interaction().toString(),
        list.path("items").get(0).path("interactionId").asString());
    var bad =
        write(
            fixture,
            source,
            "thread.answer",
            question.root(),
            question.interaction(),
            key,
            "--answers",
            "{\"answers\":[],\"answers\":[]}");
    assertEquals(ExecutionErrorCode.EXECUTION_INVALID_ARGUMENTS, bad.getErrorCode());
    var first =
        write(
            fixture,
            source,
            "thread.answer",
            question.root(),
            question.interaction(),
            key,
            "--answers",
            ANSWERS);
    assertEquals("ACCEPTED", ok(first).path("status").asString());
    assertEquals(fixture.actor(), tool(question).inputReceipt().actorId());
    materialize(question);
    long version = version(question.root());
    var replay =
        write(
            fixture,
            source,
            "thread.answer",
            question.root(),
            question.interaction(),
            key,
            "--answers",
            ANSWERS);
    assertEquals(first.getResultJson(), replay.getResultJson());
    diagnostic(
        write(fixture, source, "thread.decline", question.root(), question.interaction(), key),
        "INPUT_SUBMISSION_MISMATCH",
        "NOT_STARTED",
        key);
    assertEquals(version, version(question.root()));
  }

  @Test
  void resumesLocalApprovalsAfterTheMergedQuestionAndApprovalPage() {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = localTurn(fixture, localAgent(fixture.actor(), fixture.env()), fixture.actor());
    var expected =
        store.transaction(
            tx -> {
              tx.threads().lock(target.root()).orElseThrow();
              var local = tx.driverStorage("local", LocalExecutionStore.class);
              var run = local.lock(target.run()).orElseThrow();
              var journal = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
              var approvals = journal.withObjectProperty("approvals");
              var template = approvals.withObjectProperty("native-a");
              var ids =
                  new ArrayList<>(
                      List.of(target.question().toString(), target.approval().toString()));
              while (ids.size() < 101) {
                String id = Long.toString(tx.nextId());
                approvals.set("native-" + id, template.deepCopy().put("interactionId", id));
                ids.add(id);
              }
              local.journal(run.id(), journal.toString());
              return ids;
            });
    String root = target.root().toString();
    var first = ok(call(fixture, source, "thread.interactions", List.of(root)));
    assertTrue(first.path("hasMore").asBoolean());
    assertEquals(
        expected.subList(0, 100),
        first
            .path("items")
            .valueStream()
            .map(row -> row.path("interactionId").asString())
            .toList());
    String cursor = first.path("nextCursor").asString();
    var last = ok(call(fixture, source, "thread.interactions", List.of(root, "--cursor", cursor)));
    assertEquals(1, last.path("items").size());
    assertEquals(expected.getLast(), last.path("items").get(0).path("interactionId").asString());
    assertFalse(last.path("hasMore").asBoolean());
    assertFalse(last.has("nextCursor"));
  }

  @Test
  void localAnswerReplayIsBoundToThePlatformQuestionNotARecycledNativeId() {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = localTurn(fixture, localAgent(fixture.actor(), fixture.env()), fixture.actor());
    var pending =
        ok(call(fixture, source, "thread.interactions", List.of(target.root().toString())));
    assertEquals(
        List.of(target.question().toString(), target.approval().toString()),
        pending
            .path("items")
            .valueStream()
            .map(row -> row.path("interactionId").asString())
            .toList());
    var approval = UUID.randomUUID();
    assertEquals(
        "DENIED",
        ok(write(fixture, source, "thread.deny", target.root(), target.approval(), approval))
            .path("status")
            .asString());
    assertEquals(
        "DENIED",
        ok(write(fixture, source, "thread.deny", target.root(), target.approval(), approval))
            .path("status")
            .asString());
    diagnostic(
        write(fixture, source, "thread.approve", target.root(), target.approval(), approval),
        "LOCAL_APPROVAL_ALREADY_DECIDED",
        "NOT_STARTED",
        approval);

    var key = UUID.randomUUID();
    assertEquals(
        "PENDING",
        ok(write(fixture, source, "thread.decline", target.root(), target.question(), key))
            .path("status")
            .asString());
    for (String status : List.of("UNKNOWN", "REJECTED")) {
      store.transaction(
          tx -> {
            tx.threads().lock(target.root()).orElseThrow();
            var local = tx.driverStorage("local", LocalExecutionStore.class);
            var run = local.lock(target.run()).orElseThrow();
            var journal = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
            journal
                .withObjectProperty("answerAttempts")
                .withObjectProperty(key.toString())
                .put("status", status)
                .put("resultCode", "private native diagnostic");
            local.journal(run.id(), journal.toString());
            return null;
          });
      var result = write(fixture, source, "thread.decline", target.root(), target.question(), key);
      boolean unknown = "UNKNOWN".equals(status);
      diagnostic(
          result,
          unknown ? "OUTCOME_UNKNOWN" : "LOCAL_ANSWER_REJECTED",
          unknown ? "UNKNOWN" : "FAILED",
          key);
      assertFalse(result.getResultJson().contains("private native diagnostic"));
    }
    Long replacement =
        store.transaction(
            tx -> {
              tx.threads().lock(target.root()).orElseThrow();
              var local = tx.driverStorage("local", LocalExecutionStore.class);
              var run = local.lock(target.run()).orElseThrow();
              var journal = (ObjectNode) HarnessJson.STRICT_DECIMAL.readTree(run.journal());
              var newId = tx.nextId();
              journal.put("questionInteractionId", Long.toString(newId));
              journal.remove("answerRequestId");
              journal
                  .withObjectProperty("answerAttempts")
                  .withObjectProperty(key.toString())
                  .put("status", "ACCEPTED")
                  .put("resultCode", "DECLINED")
                  .remove("answerJson");
              local.journal(run.id(), journal.toString());
              return newId;
            });
    assertEquals(
        "ACCEPTED",
        ok(write(fixture, source, "thread.decline", target.root(), target.question(), key))
            .path("status")
            .asString());
    forbidden(
        write(
            fixture,
            source,
            "thread.decline",
            target.root(),
            target.question(),
            UUID.randomUUID()));
    diagnostic(
        write(fixture, source, "thread.decline", target.root(), replacement, key),
        "LOCAL_QUESTION_ALREADY_ANSWERED",
        "NOT_STARTED",
        key);
    var answer =
        write(
            fixture,
            source,
            "thread.answer",
            target.root(),
            replacement,
            UUID.randomUUID(),
            "--answers",
            "{\"answers\":{\"q\":{\"text\":\"next\"}}}");
    assertEquals("PENDING", ok(answer).path("status").asString());
  }

  @Test
  void captureDoesNotSurviveRevocationOfTheTargetShare() {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = builtinWait(fixture, fixture.actor(), false);
    var admitted = executions.find(source.run()).orElseThrow();
    // Commit the grant removal without asynchronously stopping the target, so the lock-time
    // authorization check (not a stopped Tool) must account for the refusal.
    assertEquals(
        1,
        jdbc.update(
            "delete from agent_share where user_id=? and agent_id=?",
            fixture.actor(),
            fixture.builtin()));
    assertTrue(executions.find(source.run()).isPresent());
    assertEquals(
        "RESOURCE_NOT_FOUND",
        assertThrows(
                DomainException.class,
                () ->
                    interactions.decide(
                        admitted,
                        source.run(),
                        target.root(),
                        target.interaction(),
                        UUID.randomUUID(),
                        ToolApprovalDecision.ALLOWED))
            .reason());
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool(target).status());
    shareAgent(fixture.actor(), fixture.builtin());
    assertEquals(
        ToolApprovalDecision.ALLOWED.name(),
        ok(write(
                fixture,
                source,
                "thread.approve",
                target.root(),
                target.interaction(),
                UUID.randomUUID()))
            .path("status")
            .asString());
  }

  @Test
  void rechecksTheActualExecutionAfterWaitingForItsThreadLock() throws Exception {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = builtinWait(fixture, fixture.actor(), false);
    var key = UUID.randomUUID();
    try (var executor = Executors.newSingleThreadExecutor()) {
      var pending =
          store.transaction(
              tx -> {
                tx.threads().lock(source.root()).orElseThrow();
                var backend = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                var result =
                    executor.submit(
                        () ->
                            write(
                                fixture,
                                source,
                                "thread.approve",
                                target.root(),
                                target.interaction(),
                                key));
                awaitBlocked(backend);
                var active = tx.exits().find(source.run()).orElseThrow();
                tx.exits()
                    .confirm(active, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
                    .orElseThrow();
                return result;
              });
      forbidden(pending.get(15, TimeUnit.SECONDS));
    }
    assertEquals(ToolInvocationStatus.WAITING_APPROVAL, tool(target).status());
  }

  @Test
  void competingApprovalDecisionsOnlyWriteOnceAndTheWinnerCanReplay() throws Exception {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = builtinWait(fixture, fixture.actor(), false);
    long before = version(target.root());
    var start = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var allowKey = UUID.randomUUID();
      var denyKey = UUID.randomUUID();
      var allow =
          executor.submit(
              () -> {
                start.await(15, TimeUnit.SECONDS);
                return write(
                    fixture,
                    source,
                    "thread.approve",
                    target.root(),
                    target.interaction(),
                    allowKey);
              });
      var deny =
          executor.submit(
              () -> {
                start.await(15, TimeUnit.SECONDS);
                return write(
                    fixture, source, "thread.deny", target.root(), target.interaction(), denyKey);
              });
      var allowed = allow.get(15, TimeUnit.SECONDS);
      var denied = deny.get(15, TimeUnit.SECONDS);
      boolean allowWon = JsonValues.readTree(allowed.getResultJson()).has("status");
      var won = allowWon ? allowed : denied;
      var lost = allowWon ? denied : allowed;
      diagnostic(lost, "APPROVAL_DECISION_MISMATCH", "NOT_STARTED", allowWon ? denyKey : allowKey);
      var status = allowWon ? "ALLOWED" : "DENIED";
      var key = allowWon ? allowKey : denyKey;
      assertEquals(status, ok(won).path("status").asString());
      assertEquals(key, tool(target).approval().decisionId());
      assertEquals(fixture.actor(), tool(target).approval().actorId());
      var replay =
          write(
              fixture,
              source,
              allowWon ? "thread.approve" : "thread.deny",
              target.root(),
              target.interaction(),
              key);
      assertEquals(won.getResultJson(), replay.getResultJson());
    }
    assertEquals(before + 1, version(target.root()));
  }

  @Test
  void borrowedAgentCannotWriteAfterRecipientDropsCollaborate() {
    var fixture = fixture();
    var source = localTurn(fixture, fixture.agent(), fixture.actor());
    var target = localTurn(fixture, localAgent(fixture.actor(), fixture.env()), fixture.actor());
    assertEquals(
        1,
        jdbc.update(
            "update agent_share set cli_permissions='{READ}' where agent_id=? and user_id=?",
            fixture.agent(),
            fixture.actor()));
    forbidden(
        write(fixture, source, "thread.deny", target.root(), target.approval(), UUID.randomUUID()));
    ok(call(fixture, source, "thread.interactions", List.of(target.root().toString())));
  }

  private void addSpace(Long space, Long actor) {
    jdbc.update(
        "with added as (insert into space(id,title,owner_user_id) values (?, 'Interaction test',?) returning id) insert into space_member(space_id,user_id) select added.id,u.id from added cross join user_account u where u.id in (?,?)",
        space,
        OWNER,
        OWNER,
        actor);
  }

  private Fixture fixture() {
    Long actor = nextId();
    Long space = nextId();
    jdbc.update(
        "insert into user_account (id, username, password_hash, role) values (?, ?, 'fixture', 'USER')",
        actor,
        "member-" + actor);
    addSpace(space, actor);
    Long env = nextId();
    jdbc.update(
        "insert into environment (id, owner_user_id, name, config) values (?, ?, ?, '{}'::jsonb)",
        env,
        OWNER,
        "interaction-" + env);
    jdbc.update("insert into environment_share(user_id,environment_id) values (?,?)", actor, env);
    Long builtin =
        jdbc.queryForObject(
            "select id from agent where owner_user_id=? and name='default-assistant'",
            Long.class,
            OWNER);
    shareAgent(actor, builtin);
    var environment = EnvironmentId.of(env);
    return new Fixture(actor, space, environment, builtin, localAgent(actor, environment));
  }

  private Long localAgent(Long actor, EnvironmentId environment) {
    Long agent = nextId();
    jdbc.update(
        "insert into agent (id, owner_user_id, name, driver, environment_id, runtime, cli_permissions) values (?, ?, ?, 'local', ?, 'claude', '{READ,COLLABORATE}')",
        agent,
        OWNER,
        "native-" + agent,
        environment.value());
    jdbc.update(
        "insert into agent_share(user_id,agent_id,cli_permissions) values (?,?,'{READ,COLLABORATE}')",
        actor,
        agent);
    return agent;
  }

  private void shareAgent(Long actor, Long agent) {
    jdbc.update("insert into agent_share(user_id,agent_id) values (?,?)", actor, agent);
  }

  private Long root(Fixture fixture, Long actor, BranchSettings settings) {
    Long session = nextId();
    Long root = nextId();
    runtime.createSession(
        session, root, "Review", settings, null, ignored -> {}, AcceptancePreflight.IDENTITY);
    jdbc.update(
        """
        insert into space_session (workspace_mode, folder_id, space_id, session_id, position, environment_id, cwd, created_by_user_id)
        select 'EXISTING', null, g.id, ?,
          (select coalesce(max(i.position)+1, 0) from space_session i where i.space_id=g.id),
          ?, ?, ? from space g where g.id = ?
        """,
        session,
        fixture.env().value(),
        CWD,
        actor,
        fixture.space());
    return root;
  }

  private Native localTurn(Fixture fixture, Long agent, Long actor) {
    var settings =
        new BranchSettings(agent, new ExecutionSelection("local", "{\"runtime\":\"claude\"}"));
    Long root = root(fixture, actor, settings);
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(root).orElseThrow();
          Long session = thread.sessionId();
          var identity = identity(tx, fixture, actor, agent, "local");
          Long launch = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      launch,
                      session,
                      thread.headEntryId(),
                      NativeLaunchPayload.execution(
                          identity, settings, root, List.of(AgentMessage.user("Review"))),
                      tx.now()));
          tx.threads().update(thread.advanceHead(launch, tx.now()));
          Long run = tx.nextId();
          Long question = tx.nextId();
          Long approval = tx.nextId();
          var journal =
              (ObjectNode)
                  HarnessJson.STRICT_DECIMAL.readTree(
                      """
          {"question":{"type":"question","requestId":"native-q","question":{"questions":[{"id":"q","question":"Which result?"}]}},
           "approvals":{"native-a":{"tool":"ReviewTool","argumentsJson":"{}","action":{"kind":"run_command"}}}}
          """);
          journal
              .put("questionInteractionId", question.toString())
              .put("questionCreatedAt", tx.now().toEpochMilli());
          journal
              .withObjectProperty("approvals")
              .withObjectProperty("native-a")
              .put("interactionId", approval.toString())
              .put("createdAt", tx.now().toEpochMilli());
          var plan =
              new LocalTurnPlan(
                  "claude",
                  "",
                  "",
                  "",
                  List.of(),
                  CWD,
                  "",
                  "",
                  "",
                  List.of(
                      new LocalTurnPlan.Input(LocalTurnPlan.InputType.TEXT, null, null, "Review")),
                  false);
          var local = tx.driverStorage("local", LocalExecutionStore.class);
          local.insert(
              new LocalExecutionStore.Execution(
                  run,
                  session,
                  root,
                  launch,
                  fixture.env().value(),
                  HarnessJson.STRICT_DECIMAL.writeValueAsString(plan),
                  journal.toString(),
                  null,
                  null,
                  false,
                  null,
                  0,
                  null,
                  null,
                  null,
                  null));
          local.authorize(run, UUID.randomUUID(), UUID.randomUUID());
          local.accept(run);
          ExecutionExitLedger.register(
              tx,
              run,
              root,
              run,
              1,
              UUID.randomUUID(),
              ExecutionExitKind.LOCAL_EXECUTION,
              null,
              fixture.env(),
              launch);
          return new Native(root, identity.controlId(), run, question, approval);
        });
  }

  private Wait builtinWait(Fixture fixture, Long actor, boolean input) {
    var settings = new BranchSettings(fixture.builtin(), BuiltinExecution.of(11L, "default"));
    Long root = root(fixture, actor, settings);
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(root).orElseThrow();
          Long session = thread.sessionId();
          var identity = identity(tx, fixture, actor, fixture.builtin(), "builtin");
          Long start = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      start,
                      session,
                      thread.headEntryId(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, root, identity),
                      tx.now()));
          Long user = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      user,
                      session,
                      start,
                      new MessagePayload(AgentMessage.user("Review"), null, null),
                      tx.now()));
          String toolName = input ? "ask_user" : "shell";
          String args =
              input
                  ? "{\"questions\":[{\"question\":\"Which release?\",\"options\":[{\"label\":\"stable\"},{\"label\":\"canary\"}]}]}"
                  : "{}";
          var binding =
              new ToolBinding(
                  new AgentToolDefinition(
                      new ToolDescriptor(
                          toolName,
                          "Review step",
                          toolName,
                          new InputSchema("arguments", Map.of(), Set.of(), true),
                          ToolSideEffect.READ_ONLY,
                          Duration.ofSeconds(30)),
                      ToolVisibility.SELECTABLE),
                  EnvironmentSupport.NONE,
                  null,
                  null,
                  null);
          var call = new ToolCall("test-call", toolName, args);
          Long assistant = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      assistant,
                      session,
                      user,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new ToolCallMessageContent(
                                      call.id(), toolName, toolName, call.argumentsJson()))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(1, 1, 0, 0, Map.of(), null, null)),
                          null),
                      tx.now()));
          Long id = tx.nextId();
          var ready =
              new ToolInvocation(
                  id,
                  root,
                  start,
                  assistant,
                  0,
                  call,
                  binding,
                  ToolInvocationStatus.READY,
                  0,
                  null,
                  null,
                  null,
                  tx.now(),
                  tx.now(),
                  null);
          tx.tools().insert(List.of(ready));
          tx.tools()
              .update(
                  List.of(
                      input
                          ? ready.requestInput(tx.now())
                          : ready.requestApproval("Review", null, tx.now())));
          tx.threads().update(thread.advanceHead(assistant, tx.now()));
          return new Wait(root, id);
        });
  }

  private TurnIdentity identity(
      HarnessStore.Transaction tx, Fixture fixture, Long actor, Long agent, String driver) {
    return new TurnIdentity(
        tx.nextId(),
        actor,
        fixture.space(),
        new TurnIdentity.AgentRef(agent, OWNER, driver),
        new TurnIdentity.Placement(fixture.env().value(), OWNER, CWD),
        List.of());
  }

  private void materialize(Wait question) {
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(question.root()).orElseThrow();
          var tool = tx.tools().lock(question.interaction()).orElseThrow();
          Long result = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      result,
                      thread.sessionId(),
                      thread.headEntryId(),
                      new HistoryPayloadMapper().toolResultPayload(tool, ImageInputTier.P1080),
                      tx.now()));
          tx.threads().update(thread.advanceHead(result, tx.now()));
          tx.tools().deleteByIds(List.of(tool.id()));
          return null;
        });
  }

  private long version(Long root) {
    return store.readSnapshot(tx -> tx.threads().find(root).orElseThrow().version());
  }

  private ToolInvocation tool(Wait target) {
    return store.readSnapshot(tx -> tx.tools().find(target.interaction()).orElseThrow());
  }

  private ExecutionResult write(
      Fixture fixture, Native source, String name, Long root, Long id, UUID key, String... extra) {
    var args =
        new ArrayList<>(
            List.of(root.toString(), "--key", key.toString(), "--interaction", id.toString()));
    args.addAll(List.of(extra));
    return call(fixture, source, name, args);
  }

  private ExecutionResult call(Fixture fixture, Native source, String name, List<String> args) {
    return operations.handle(
        fixture.env(),
        ExecutionCall.newBuilder()
            .setOperation(name)
            .addAllArgs(args)
            .setExecution(
                ExecutionIdentity.newBuilder()
                    .setExecutionId(source.run())
                    .setControlId(source.control())
                    .setCwd(CWD))
            .build());
  }

  private static JsonNode ok(ExecutionResult result) {
    assertTrue(result.hasResultJson(), result::toString);
    var body = JsonValues.readTree(result.getResultJson());
    assertFalse(body.has("outcome"), result::toString);
    return body;
  }

  private static void diagnostic(ExecutionResult result, String code, String outcome, UUID key) {
    var body = JsonValues.readTree(result.getResultJson());
    assertEquals(code, body.path("code").asString());
    assertEquals(outcome, body.path("outcome").asString());
    assertEquals(key.toString(), body.path("key").asString());
  }

  private static void forbidden(ExecutionResult result) {
    assertEquals(ExecutionErrorCode.EXECUTION_FORBIDDEN, result.getErrorCode());
  }

  private void awaitBlocked(Integer blocker) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      // A new admission connection may not exist in the observer's first statistics snapshot.
      jdbc.execute("select pg_stat_clear_snapshot()");
      if (Boolean.TRUE.equals(
          jdbc.queryForObject(
              """
          select exists (select 1 from pg_stat_activity
             where datname=current_database() and ? = any(pg_blocking_pids(pid)))
          """,
              Boolean.class,
              blocker))) {
        return;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new AssertionError(interrupted);
      }
    }
    throw new AssertionError("CLI did not wait on the source Thread lock");
  }

  private record Fixture(Long actor, Long space, EnvironmentId env, Long builtin, Long agent) {}

  private record Native(Long root, Long control, Long run, Long question, Long approval) {}

  private record Wait(Long root, Long interaction) {}
}
