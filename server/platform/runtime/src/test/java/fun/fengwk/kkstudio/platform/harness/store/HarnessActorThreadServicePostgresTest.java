package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantErrorPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.rootEntry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.session;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.platform.account.StudioPrincipal;
import fun.fengwk.kkstudio.platform.account.role.StudioRole;
import fun.fengwk.kkstudio.platform.harness.access.HarnessPlacementQuery;
import fun.fengwk.kkstudio.platform.harness.access.HarnessVisibility;
import fun.fengwk.kkstudio.platform.harness.access.SpaceAccess;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations;
import fun.fengwk.kkstudio.platform.harness.access.SpaceRelations.Placement;
import fun.fengwk.kkstudio.platform.harness.dto.HarnessActorThreadDTO;
import fun.fengwk.kkstudio.platform.harness.http.HarnessActorThreadService;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

class HarnessActorThreadServicePostgresTest {
  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");
  private static final String SPACE_TITLE = "Authorized Chat Space";
  private static final String HASH = "a".repeat(64);
  private final Long actor = nextFixtureId();
  private final Long other = nextFixtureId();
  private final Long spaceId = nextFixtureId();
  private final Long environmentId = nextFixtureId();
  private HarnessStore store;
  private JdbcClient jdbc;
  private HarnessRuntime runtime;
  private HarnessActorThreadService service;
  private HarnessVisibility visibility;
  private TransactionTemplate reads;
  private int nextSpacePosition;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var dataSource = PostgresqlHarnessStoreFixture.dataSource();
    jdbc = JdbcClient.create(dataSource);
    var placement = new HarnessPlacementQuery(jdbc);
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (thread, session, path, preparationJson) -> null),
            () -> null);
    insertUserAndSpace();
    var spaces = databaseRelations();
    var access = new SpaceAccess(spaces, null, jdbc, null, null);
    visibility = new HarnessVisibility(access, placement);
    service = new HarnessActorThreadService(runtime, placement, visibility, spaces);
    reads = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    reads.setReadOnly(true);
    reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  /** Exercise the real PostgreSQL runtime facts in the same read-only snapshot as visibility. */
  @Test
  void projectsRuntimeStatusAndActiveActorLikeFullSnapshots() {
    var queued = newRoot(1);
    queue(queued.id(), actor, 1);
    var running = newRoot(2);
    openTurn(running.id(), actor, 2);
    queue(running.id(), other, 2);
    var continuation = newRoot(3);
    closeTurn(continuation.id(), actor, 3, TurnEndOutcome.COMPLETED, true);
    var waiting = newRoot(4);
    closeTurn(waiting.id(), actor, 4, TurnEndOutcome.FAILED, false);
    addWaitingChild(waiting);
    var exitPending = newRoot(5);
    closeTurn(exitPending.id(), actor, 5, TurnEndOutcome.FAILED, false);
    store.transaction(
        tx -> {
          tx.threads().lock(exitPending.id()).orElseThrow();
          tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      nextFixtureId(),
                      exitPending.id(),
                      nextFixtureId(),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.DRIVER,
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      T0,
                      null,
                      null));
          return null;
        });
    var stopped = newRoot(6);
    openTurn(stopped.id(), actor, 6);
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(stopped.id(), UUID.randomUUID(), 1)));

    var rows = list();
    assertStatus(rows, queued.id(), ThreadRuntimeStatus.RUNNING, actor);
    assertStatus(rows, running.id(), ThreadRuntimeStatus.RUNNING, actor);
    assertStatus(rows, continuation.id(), ThreadRuntimeStatus.RUNNING, actor);
    assertStatus(rows, waiting.id(), ThreadRuntimeStatus.WAITING, actor);
    assertStatus(rows, exitPending.id(), ThreadRuntimeStatus.EXIT_PENDING, actor);
    assertStatus(rows, stopped.id(), ThreadRuntimeStatus.IDLE, null);
  }

  /** 同一个 head 与同一个最近自有 Turn 结果下，活动事实变化得到四种运行状态，互不覆盖。 */
  @Test
  void sameHeadKeepsFourRuntimeStatesSeparateFromLastTurnResult() {
    var root = newRoot(1);
    Long end = closeTurn(root.id(), actor, 1, TurnEndOutcome.COMPLETED, false);
    Long turnStart = turnStartOf(end);
    assertEquals(ThreadRuntimeStatus.IDLE, singleRow(root.id()).getStatus());
    Long head = runtime.getCurrentThreadSnapshot(root.id()).thread().headEntryId();

    Long exitId = nextFixtureId();
    store.transaction(
        tx -> {
          tx.threads().lock(root.id()).orElseThrow();
          tx.exits()
              .register(
                  ExecutionExitFixtures.fact(
                      exitId,
                      root.id(),
                      nextFixtureId(),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.DRIVER,
                      null,
                      null,
                      ExecutionExitState.UNCONFIRMED,
                      T0,
                      null,
                      null));
          return null;
        });
    assertStateAtHead(root.id(), head, turnStart, end, ThreadRuntimeStatus.EXIT_PENDING);

    store.transaction(
        tx -> {
          tx.threads().lock(root.id()).orElseThrow();
          var fact = tx.exits().loadUnconfirmed(root.id()).getFirst();
          tx.exits().confirm(fact, ExecutionExitState.NOT_STARTED, T0.plusSeconds(10));
          return null;
        });
    addWaitingChild(runtime.getCurrentThreadSnapshot(root.id()).thread());
    assertStateAtHead(root.id(), head, turnStart, end, ThreadRuntimeStatus.WAITING);

    queue(root.id(), actor, 5);
    assertStateAtHead(root.id(), head, turnStart, end, ThreadRuntimeStatus.RUNNING);
  }

  /** STOPPED / CANCELLED 与无自有闭合回合不冒充成功；执行控制仍保留 STOPPED。 */
  @Test
  void projectsCancelledAndMissingOwnedHistoryWithoutInferringSuccess() {
    var cancelled = newRoot(1);
    Long cancelledEnd = closeTurn(cancelled.id(), actor, 1, TurnEndOutcome.CANCELLED, false);
    var noOwn = newRoot(2);
    openTurn(noOwn.id(), other, 2);
    queue(noOwn.id(), actor, 3);
    var stopped = newRoot(3);
    openTurn(stopped.id(), actor, 4);
    runtime.stopTurn(
        TurnControlCommands.stop(runtime, new StopCommand(stopped.id(), UUID.randomUUID(), 1)));

    var cancelledRow = singleRow(cancelled.id());
    assertEquals(ThreadRuntimeStatus.IDLE, cancelledRow.getStatus());
    assertEquals(TurnEndOutcome.CANCELLED, cancelledRow.getLastExecution().outcome());
    assertEquals(
        turnStartOf(cancelledEnd).toString(), cancelledRow.getLastExecution().turnStartEntryId());

    var openRow = singleRow(noOwn.id());
    assertEquals(ThreadRuntimeStatus.RUNNING, openRow.getStatus());
    assertEquals(null, openRow.getLastExecution());

    var stoppedRow = singleRow(stopped.id());
    assertEquals(ThreadRuntimeStatus.IDLE, stoppedRow.getStatus());
    assertEquals(TurnEndOutcome.STOPPED, stoppedRow.getLastExecution().outcome());
    var state = store.readSnapshot(tx -> tx.threads().find(stopped.id()).orElseThrow());
    assertEquals(ThreadExecutionControl.STOPPED, state.executionControl());
  }

  private HarnessActorThreadDTO singleRow(Long threadId) {
    return list().stream()
        .filter(row -> row.getThreadId().equals(threadId.toString()))
        .findFirst()
        .orElseThrow();
  }

  private void assertStateAtHead(
      Long threadId, Long head, Long turnStart, Long end, ThreadRuntimeStatus expectedRuntime) {
    assertEquals(
        expectedRuntime, runtime.getThreadStatuses(List.of(threadId)).getFirst().runtimeStatus());
    assertEquals(expectedRuntime, singleRow(threadId).getStatus());
    assertEquals(head, runtime.getCurrentThreadSnapshot(threadId).thread().headEntryId());
    var last = singleRow(threadId).getLastExecution();
    assertEquals(turnStart.toString(), last.turnStartEntryId());
    assertEquals(end.toString(), last.endEntryId());
    assertEquals(TurnEndOutcome.COMPLETED, last.outcome());
  }

  private Long turnStartOf(Long endEntryId) {
    var end = store.readSnapshot(tx -> tx.entries().find(endEntryId).orElseThrow()).payload();
    return ((TurnEndPayload) end).turnStartEntryId();
  }

  /** main is only a display name: row labels always use both Session and Thread names. */
  @Test
  void labelsRowsWithoutTreatingMainAsThreadIdentity() {
    var initial = newRoot(1);
    queue(initial.id(), actor, 1);
    jdbc.sql("update harness_session set title = 'Fix login' where id = :id")
        .param("id", initial.sessionId())
        .update();
    jdbc.sql("update harness_thread set name = 'main' where id = :id")
        .param("id", initial.id())
        .update();

    jdbc.sql("update harness_thread set name = 'try again' where id = :id")
        .param("id", initial.id())
        .update();
    Long alternativeId = TestIds.id(99);
    store.transaction(
        tx -> {
          var alternative = thread(alternativeId, initial.sessionId(), initial.headEntryId(), null);
          tx.threads().insert(alternative);
          return null;
        });
    jdbc.sql("update harness_thread set name = 'main' where id = :id")
        .param("id", alternativeId)
        .update();
    queue(alternativeId, actor, 2);

    var names = new HashMap<Long, String>();
    list().forEach(row -> names.put(Long.valueOf(row.getThreadId()), row.getName()));
    assertEquals(
        Map.of(initial.id(), "Fix login · try again", alternativeId, "Fix login · main"), names);
  }

  @Test
  void visibilityAndSnapshotShareOneCutAcrossRevocationAndDeletion() {
    var principal = new StudioPrincipal(actor, StudioRole.USER);
    var retained = newRoot(1);
    var deleted = newRoot(2);
    try (var writer = Executors.newSingleThreadExecutor()) {
      reads.executeWithoutResult(
          status -> {
            visibility.requireThread(principal, retained.id());
            visibility.requireThread(principal, deleted.id());
            var committed =
                writer.submit(
                    () -> {
                      assertEquals(
                          1,
                          jdbc.sql(
                                  "delete from chat_space_member where space_id = :space and user_id = :actor")
                              .param("space", spaceId)
                              .param("actor", actor)
                              .update());
                      runtime.deleteSessions(
                          List.of(deleted.sessionId()),
                          ids ->
                              jdbc.sql("delete from chat_space_session where session_id = :id")
                                  .param("id", deleted.sessionId())
                                  .update(),
                          ids -> {});
                    });
            try {
              committed.get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
              throw new AssertionError(failure);
            }
            visibility.requireThread(principal, retained.id());
            assertEquals(retained, runtime.getCurrentThreadSnapshot(retained.id()).thread());
            assertEquals(
                deleted.headEntryId(),
                runtime.getThreadSnapshot(deleted.id()).entrySlice().entries().getLast().id());
          });
    }
    reads.executeWithoutResult(
        status -> {
          assertThrows(
              DomainException.class, () -> visibility.requireThread(principal, retained.id()));
          assertThrows(
              DomainException.class, () -> visibility.requireThread(principal, deleted.id()));
        });
    assertThrows(DomainException.class, () -> runtime.getThreadSnapshot(deleted.id()));
  }

  /** Persisted membership authorizes the real title and revoking it hides the Status row. */
  @Test
  void includesAuthorizedSpaceOnTheWireAndHidesItAfterMembershipRevocation() {
    var root = newRoot(1);
    queue(root.id(), actor, 1);

    var row = list().getFirst();
    JsonNode json = JsonMapper.builder().build().valueToTree(row);
    assertTrue(json.has("chatSpaceId"));
    assertEquals(spaceId.toString(), json.get("chatSpaceId").stringValue());
    assertTrue(json.has("chatSpaceName"));
    assertEquals(SPACE_TITLE, json.get("chatSpaceName").stringValue());

    jdbc.sql("delete from chat_space_member where space_id = :space and user_id = :actor")
        .param("space", spaceId)
        .param("actor", actor)
        .update();

    assertTrue(list().isEmpty());
  }

  /** Only an ended turn by the requesting Actor and owned by the named Thread can fail its row. */
  @Test
  void isolatesPersonalOutcomesFromLaterActorsAndInheritedHistory() {
    var source = newRoot(1);
    Long cut = closeTurn(source.id(), actor, 1, TurnEndOutcome.FAILED, false);
    closeTurn(source.id(), other, 2, TurnEndOutcome.COMPLETED, false);
    Long branchId = TestIds.id(2);
    var branch =
        runtime.createExecutionBranch(
            source.id(),
            null,
            cut,
            branchId,
            "Branch",
            opening(actor, "first branch turn"),
            AcceptancePreflight.IDENTITY);
    openTurn(source.id(), actor, 3); // An open turn must not hide the previous failure.
    var success = newRoot(3);
    closeTurn(success.id(), actor, 1, TurnEndOutcome.FAILED, false);
    closeTurn(success.id(), actor, 4, TurnEndOutcome.COMPLETED, false);
    closeTurn(success.id(), other, 5, TurnEndOutcome.FAILED, false);
    openTurn(success.id(), actor, 6); // Skip this unclosed turn when selecting the outcome.

    var rows = list();
    assertStatus(rows, source.id(), ThreadRuntimeStatus.RUNNING, actor);
    assertStatus(rows, branch.threadId(), ThreadRuntimeStatus.RUNNING, actor);
    assertEquals(TurnEndOutcome.FAILED, singleRow(source.id()).getLastExecution().outcome());
    assertEquals(null, singleRow(branch.threadId()).getLastExecution());
    // The queued first turn makes the row RUNNING, but must not make the inherited failure owned.
    assertTrue(
        new HarnessPlacementQuery(jdbc)
            .latestOwnedExecutions(actor, List.of(branch.threadId()))
            .isEmpty());
    assertStatus(rows, success.id(), ThreadRuntimeStatus.RUNNING, actor);
    var owned =
        new HarnessPlacementQuery(jdbc)
            .latestOwnedExecutions(actor, List.of(source.id(), success.id()));
    assertEquals(TurnEndOutcome.FAILED, owned.get(source.id()).outcome());
    assertEquals(TurnEndOutcome.COMPLETED, owned.get(success.id()).outcome());
  }

  /**
   * A hidden candidate consumes its place in the first 50; the next candidate is not backfilled.
   */
  @Test
  void filtersVisibilityAfterStableTruncation() {
    Long hiddenSpace = nextFixtureId();
    insertSpace(hiddenSpace, "Non-member Space");
    for (int id = 52; id > 0; id--) {
      var root = newRoot(id);
      queue(root.id(), actor, id == 52 ? 2 : 1);
      if (id == 52) {
        jdbc.sql(
                "update chat_space_session set updated_at = current_timestamp, space_id = :space, group_id = (select id from chat_space_group where space_id = :space and kind = 'ROOT') where session_id = :session")
            .param("space", hiddenSpace)
            .param("session", root.sessionId())
            .update();
      }
    }
    var rows = list();
    assertEquals(49, rows.size());
    for (int i = 0; i < rows.size(); i++) {
      assertEquals(Long.toString(i + 1), rows.get(i).getThreadId());
    }
  }

  @Test
  void exposesOwnedEndFactsWithoutSubstitutingAnotherActorsOutcome() {
    var completed = newRoot(1);
    Long completedEnd = closeTurn(completed.id(), actor, 1, TurnEndOutcome.COMPLETED, false);
    var failed = newRoot(2);
    Long failedEnd = closeTurn(failed.id(), actor, 2, TurnEndOutcome.FAILED, false);
    closeTurn(failed.id(), other, 3, TurnEndOutcome.COMPLETED, false);
    var stopped = newRoot(3);
    Long stoppedEnd = closeTurn(stopped.id(), actor, 4, TurnEndOutcome.STOPPED, false);
    var rows = list();
    for (var row : rows) {
      var last = row.getLastExecution();
      Long id = Long.valueOf(row.getThreadId());
      Long expectedEnd =
          id.equals(completed.id())
              ? completedEnd
              : id.equals(failed.id()) ? failedEnd : stoppedEnd;
      TurnEndOutcome expectedOutcome =
          id.equals(completed.id())
              ? TurnEndOutcome.COMPLETED
              : id.equals(failed.id()) ? TurnEndOutcome.FAILED : TurnEndOutcome.STOPPED;
      assertEquals(expectedEnd.toString(), last.endEntryId());
      assertEquals(turnStartOf(expectedEnd).toString(), last.turnStartEntryId());
      assertEquals(expectedOutcome, last.outcome());
      assertTrue(last.endedAt() != null);
    }
    assertEquals(3, rows.size());
  }

  private List<HarnessActorThreadDTO> list() {
    return reads.execute(ignored -> service.list(new StudioPrincipal(actor, StudioRole.USER)));
  }

  private void assertStatus(
      List<HarnessActorThreadDTO> rows,
      Long thread,
      ThreadRuntimeStatus runtimeStatus,
      Long currentActor) {
    var full = runtime.getThreadSnapshot(thread);
    assertEquals(runtimeStatus, full.runtimeStatus());
    var fullIdentity = full.activeIdentity();
    assertEquals(currentActor, fullIdentity == null ? null : fullIdentity.actorId());
    var light = runtime.getThreadStatuses(List.of(thread)).getFirst();
    assertEquals(full.thread(), light.thread());
    assertEquals(full.runtimeStatus(), light.runtimeStatus());
    assertEquals(fullIdentity, light.activeTurn());
    var row =
        rows.stream()
            .filter(item -> item.getThreadId().equals(thread.toString()))
            .findFirst()
            .orElseThrow();
    assertEquals(runtimeStatus, row.getStatus());
    var owned =
        new HarnessPlacementQuery(jdbc).latestOwnedExecutions(actor, List.of(thread)).get(thread);
    if (owned == null) {
      assertEquals(null, row.getLastExecution());
    } else {
      assertEquals(owned.turnStartEntryId().toString(), row.getLastExecution().turnStartEntryId());
      assertEquals(owned.endEntryId().toString(), row.getLastExecution().endEntryId());
      assertEquals(owned.outcome(), row.getLastExecution().outcome());
      assertEquals(owned.endedAt(), row.getLastExecution().endedAt());
    }
    assertEquals(currentActor == null ? null : currentActor.toString(), row.getCurrentActorId());
    assertEquals(full.thread().updatedAt(), row.getUpdatedAt());
  }

  private ThreadState newRoot(int id) {
    var root =
        store.transaction(
            tx -> {
              Long thread = TestIds.id(id);
              Long sessionId = tx.nextId();
              Long head = tx.nextId();
              tx.sessions().insert(session(sessionId));
              tx.entries().insert(rootEntry(head, sessionId));
              var created = thread(thread, sessionId, head, null);
              tx.threads().insert(created);
              return created;
            });
    jdbc.sql(
            """
        insert into chat_space_session
          (workspace_mode, space_id, group_id, position, session_id, environment_id, cwd, created_by_user_id)
        values ('EXISTING',:space, (select id from chat_space_group where space_id = :space and kind = 'ROOT'), :position, :session, :environment, '/', :actor)
        """)
        .param("space", spaceId)
        .param("position", nextSpacePosition++)
        .param("session", root.sessionId())
        .param("environment", environmentId)
        .param("actor", actor)
        .update();
    return root;
  }

  private void insertUserAndSpace() {
    jdbc.sql(
            "insert into studio_user (id, username, password_hash, role)"
                + " values (:id, :username, 'test', 'USER')")
        .param("id", actor)
        .param("username", actor.toString())
        .update();
    jdbc.sql(
            "insert into environment (id, owner_user_id, name, config)"
                + " values (:id, :owner, 'status-test', '{}'::jsonb)")
        .param("id", environmentId)
        .param("owner", actor)
        .update();
    insertSpace(spaceId, SPACE_TITLE);
    jdbc.sql(
            "insert into chat_space_member (space_id, user_id, role)"
                + " values (:space, :actor, 'OWNER')")
        .param("space", spaceId)
        .param("actor", actor)
        .update();
  }

  private void insertSpace(Long id, String title) {
    jdbc.sql("insert into chat_space (id, title) values (:id, :title)")
        .param("id", id)
        .param("title", title)
        .update();
    jdbc.sql(
            "insert into chat_space_group (id, space_id, kind, name) values (?, ?, 'ROOT', 'Root')")
        .params(nextFixtureId(), id)
        .update();
  }

  /** Use real persisted placement and membership rows behind the production SpaceAccess. */
  private SpaceRelations databaseRelations() {
    var relations = mock(SpaceRelations.class);
    when(relations.title(any(Long.class)))
        .thenAnswer(
            invocation ->
                jdbc.sql("select title from chat_space where id = :id")
                    .param("id", invocation.<Long>getArgument(0))
                    .query(String.class)
                    .optional());
    when(relations.visiblePlacements(eq(actor), anyCollection()))
        .thenAnswer(
            invocation -> {
              Collection<Long> sessionIds = invocation.getArgument(1);
              return jdbc
                  .sql(
                      """
                  select i.session_id, i.space_id, i.environment_id, i.cwd
                  from chat_space_session i
                  join chat_space_member m on m.space_id = i.space_id and m.user_id = :actor
                  where i.session_id in (:sessions)
                  """)
                  .param("actor", actor)
                  .param("sessions", sessionIds)
                  .query(
                      (rs, row) ->
                          Map.entry(
                              rs.getObject("session_id", Long.class),
                              new Placement(
                                  rs.getObject("space_id", Long.class),
                                  rs.getObject("environment_id", Long.class),
                                  rs.getString("cwd"))))
                  .list()
                  .stream()
                  .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            });
    return relations;
  }

  private Long openTurn(Long threadId, Long user, int second) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          Instant at = T0.plusSeconds(second);
          if (at.isBefore(thread.updatedAt())) {
            at = thread.updatedAt();
          }
          Long start = start(tx, thread, user, at);
          Long head = append(tx, thread, start, at, userMessagePayload());
          tx.threads().update(thread.advanceHead(head, at));
          return head;
        });
  }

  private Long closeTurn(
      Long threadId, Long user, int second, TurnEndOutcome outcome, boolean continues) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          Instant at = T0.plusSeconds(second);
          Long start = start(tx, thread, user, at);
          boolean failed = outcome == TurnEndOutcome.FAILED;
          Long input = append(tx, thread, start, at, userMessagePayload());
          Long reply =
              append(tx, thread, input, at, failed ? assistantErrorPayload() : assistantPayload());
          Long end =
              append(
                  tx,
                  thread,
                  reply,
                  at,
                  new TurnEndPayload(
                      start,
                      outcome,
                      continues,
                      failed
                          ? TurnEndReason.TURN_FAILED
                          : outcome == TurnEndOutcome.STOPPED
                              ? TurnEndReason.USER_STOP
                              : outcome == TurnEndOutcome.CANCELLED
                                  ? TurnEndReason.CANCELLED
                                  : null));
          tx.threads().update(thread.advanceHead(end, at));
          return end;
        });
  }

  private Long start(HarnessStore.Transaction tx, ThreadState thread, Long user, Instant at) {
    PostgresqlHarnessStoreFixture.seedAccounts(user);
    Long start = tx.nextId();
    var identity = identity(user, start, thread.headEntryId());
    tx.entries()
        .insert(
            new Entry(
                start,
                thread.sessionId(),
                thread.headEntryId(),
                new TurnStartPayload(
                    TurnStartReason.INPUT, branchSettings(), thread.id(), identity),
                at));
    return start;
  }

  private void queue(Long threadId, Long user, int second) {
    PostgresqlHarnessStoreFixture.seedAccounts(user);
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(threadId).orElseThrow();
          Instant at = T0.plusSeconds(second);
          tx.threads().update(thread.reserveCommandSequences(1, at));
          var message = ((MessagePayload) userMessagePayload()).message();
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          threadId,
                          thread.nextCommandSequence(),
                          new UserMessageCommandPayload(
                              message,
                              identity(user, tx.nextId(), thread.headEntryId()),
                              null,
                              null),
                          UUID.randomUUID(),
                          HASH,
                          null,
                          null,
                          null,
                          at)));
          return null;
        });
  }

  private void addWaitingChild(ThreadState parent) {
    Long child =
        store.transaction(
            tx -> {
              Long childId = tx.nextId();
              tx.threads()
                  .insert(thread(childId, parent.sessionId(), parent.headEntryId(), parent.id()));
              return childId;
            });
    queue(child, actor, 4);
    store.transaction(
        tx -> {
          tx.threads().lockTree(parent.id());
          tx.threads().lock(parent.id()).orElseThrow();
          tx.threads().lock(child).orElseThrow();
          tx.joins()
              .insert(
                  new ThreadJoin(
                      tx.nextId(),
                      parent.id(),
                      child,
                      1,
                      null,
                      0,
                      null,
                      null,
                      null,
                      T0,
                      T0,
                      JoinDelivery.NOTIFY_PARENT,
                      "Agent task",
                      null));
          return null;
        });
  }

  private static ThreadState thread(Long id, Long session, Long head, Long parent) {
    return new ThreadState(
        id,
        session,
        parent,
        head,
        ((parent == null ? ThreadKind.USER : ThreadKind.SUBAGENT) == ThreadKind.USER ? HASH : null),
        "Thread " + id,
        parent == null ? id : parent,
        null,
        parent == null ? ThreadKind.USER : ThreadKind.SUBAGENT,
        null,
        ThreadExecutionControl.RUNNABLE,
        0,
        1,
        0,
        T0,
        T0);
  }

  private static Long append(
      HarnessStore.Transaction tx,
      ThreadState thread,
      Long parent,
      Instant at,
      EntryPayload payload) {
    Long id = tx.nextId();
    tx.entries().insert(new Entry(id, thread.sessionId(), parent, payload, at));
    return id;
  }

  private OpeningTurn opening(Long user, String text) {
    var agent = new TurnIdentity.AgentRef(nextFixtureId(), user, "builtin");
    return new OpeningTurn(
        user,
        UUID.randomUUID(),
        null,
        new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text))),
        agent,
        new TurnIdentity.Placement(nextFixtureId(), TestIds.id(998), "/test"),
        TestIds.id(999));
  }

  private static TurnIdentity identity(Long user, Long turn, Long head) {
    return new TurnIdentity(
        turn,
        user,
        TestIds.id(999),
        new TurnIdentity.AgentRef(branchSettings().agentId(), user, "builtin"),
        null,
        List.of(),
        0);
  }
}
