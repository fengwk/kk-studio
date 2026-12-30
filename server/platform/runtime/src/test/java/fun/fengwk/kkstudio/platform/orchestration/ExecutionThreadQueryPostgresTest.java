package fun.fengwk.kkstudio.platform.orchestration;

import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.jdbc;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.resetStore;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedEnvironment;
import static fun.fengwk.kkstudio.platform.harness.store.LocalTurnStoreTestSupport.seedLocalTurn;
import static fun.fengwk.kkstudio.platform.orchestration.ExecutionTestRequests.admitted;
import static fun.fengwk.kkstudio.platform.orchestration.OrchestrationTestIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadStatus;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.platform.account.StudioUserLock;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentAccessQuery;
import fun.fengwk.kkstudio.platform.catalog.definition.AgentShareService;
import fun.fengwk.kkstudio.platform.daemon.protocol.ExecutionErrorCode;
import fun.fengwk.kkstudio.platform.environment.EnvironmentAccessQuery;
import fun.fengwk.kkstudio.platform.environment.EnvironmentShareService;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.store.PublicThreadHistoryQuery;

import java.util.List;
import java.util.Map;
import java.util.Optional;

class ExecutionThreadQueryPostgresTest {
  @EnableTransactionManagement
  static class Transactions {}

  @Test
  void readsWaitingFactsAndHistoryInAuthorizedSnapshotsAndRejectsDisabledActor() {
    var store = resetStore();
    var env = EnvironmentId.of(nextId());
    seedEnvironment(env.value());
    var seed = seedLocalTurn(store, env, nextId());
    var root = store.readSnapshot(tx -> tx.threads().find(seed.threadId()).orElseThrow());
    var turn =
        store.readSnapshot(
            tx ->
                ((TurnStartPayload) tx.entries().find(seed.start()).orElseThrow().payload())
                    .identity());
    var session = root.sessionId();
    var execution =
        new Execution(
            seed.controlId(),
            seed.actor(),
            session,
            session,
            root.id(),
            turn.spaceId(),
            env.value(),
            "/fixture",
            turn.agent().agentId());
    var relations = mock(SpaceRelations.class);
    when(relations.visiblePlacements(seed.actor(), List.of(session)))
        .thenReturn(Map.of(session, new Placement(turn.spaceId(), env.value(), "/fixture")));
    var jdbc = jdbc();
    var runtime = mock(HarnessRuntime.class);
    when(runtime.findThreadState(root.id()))
        .thenAnswer(
            ignored -> {
              assertThat(jdbc.queryForObject("show transaction_isolation", String.class))
                  .isEqualTo("repeatable read");
              assertThat(jdbc.queryForObject("show transaction_read_only", String.class))
                  .isEqualTo("on");
              return Optional.of(root);
            });
    when(runtime.getThreadStatuses(List.of(root.id())))
        .thenReturn(List.of(new ThreadStatus(root, ThreadRuntimeStatus.WAITING, turn)));
    var json = JsonMapper.builder().build();
    try (var context = new AnnotationConfigApplicationContext()) {
      context.register(
          Transactions.class,
          ExecutionSessionHistory.class,
          PublicThreadHistoryQuery.class,
          ExecutionThreadStatusOperation.class,
          ExecutionThreadHistoryOperation.class,
          SpaceAccess.class);
      context.registerBean(
          DataSourceTransactionManager.class,
          () -> new DataSourceTransactionManager(jdbc.getDataSource()));
      context.registerBean(JdbcClient.class, () -> JdbcClient.create(jdbc));
      context.registerBean(JsonMapper.class, () -> json);
      context.registerBean(HarnessRuntime.class, () -> runtime);
      context.registerBean(SpaceRelations.class, () -> relations);
      context.registerBean(StudioUserLock.class, () -> mock(StudioUserLock.class));
      context.registerBean(AgentAccessQuery.class, () -> mock(AgentAccessQuery.class));
      context.registerBean(EnvironmentAccessQuery.class, () -> mock(EnvironmentAccessQuery.class));
      context.registerBean(AgentShareService.class, () -> mock(AgentShareService.class));
      context.registerBean(
          EnvironmentShareService.class, () -> mock(EnvironmentShareService.class));
      context.refresh();
      var status = context.getBean(ExecutionThreadStatusOperation.class);
      var history = context.getBean(ExecutionThreadHistoryOperation.class);
      var branch = json.readTree(status.execute(admitted(execution, List.of())).getResultJson());
      assertThat(branch.path("threadId").asString()).isEqualTo(root.id().toString());
      assertThat(branch.has("activeControlId")).isFalse();
      var details =
          context.getBean("executionThreadExecution", ExecutionOperations.Operation.class);
      var empty = json.readTree(details.execute(admitted(execution, List.of())).getResultJson());
      assertThat(empty.path("activeControlId").asString()).isEqualTo(seed.controlId().toString());
      assertThat(empty.path("agent").path("id").asString())
          .isEqualTo(turn.agent().agentId().toString());
      assertThat(empty.path("agent").path("name").asString()).isEqualTo("fixture");
      assertThat(empty.path("waiting").isNull()).isTrue();

      jdbc.update(
          """
          insert into harness_shell_job (
              id, thread_id, turn_start_entry_id, environment_id, title, request, status, deadline_at
          ) values (?, ?, ?, ?, 'bg', '{}'::jsonb, 'READY', now() + interval '1 minute')
          """,
          nextId(),
          root.id(),
          seed.start(),
          env.value());
      var waiting =
          json.readTree(details.execute(admitted(execution, List.of())).getResultJson())
              .path("waiting");
      assertThat(waiting.path("subagents").asLong()).isZero();
      assertThat(waiting.path("backgroundShells").asLong()).isEqualTo(1);
      assertThat(history.execute(admitted(execution, List.of())).hasResultJson()).isTrue();

      jdbc.update("update user_account set disabled_at = now() where id = ?", seed.actor());
      assertThat(status.execute(admitted(execution, List.of())).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      assertThat(details.execute(admitted(execution, List.of())).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
      assertThat(history.execute(admitted(execution, List.of())).getErrorCode())
          .isEqualTo(ExecutionErrorCode.EXECUTION_FORBIDDEN);
    }
  }
}
