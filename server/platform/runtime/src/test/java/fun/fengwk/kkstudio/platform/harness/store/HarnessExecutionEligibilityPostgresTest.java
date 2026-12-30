package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;

import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.RevocationIdentityTestAccess;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;
import fun.fengwk.kkstudio.platform.events.DirectShareRevoked;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent;
import fun.fengwk.kkstudio.platform.events.PlatformAccessRevokedEvent.AssetType;
import fun.fengwk.kkstudio.platform.events.PostCommitDispatcher;
import fun.fengwk.kkstudio.platform.harness.access.RevokedDependencies;
import fun.fengwk.kkstudio.platform.harness.builtin.store.BuiltinActiveRoots;
import fun.fengwk.kkstudio.platform.harness.local.LocalActiveRoots;
import fun.fengwk.kkstudio.platform.harness.task.HarnessAccessRevocationListener;
import fun.fengwk.kkstudio.platform.harness.task.HarnessExecutionEligibilitySweep;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

class HarnessExecutionEligibilityPostgresTest {
  private static final Instant SAME_MILLISECOND = Instant.parse("2025-01-02T00:00:00Z");
  private HarnessStore store;
  private HarnessRuntime runtime;
  private JdbcTemplate jdbc;
  private HarnessExecutionEligibility eligibility;
  private HarnessRevocationQuery revocations;
  private List<DriverActivity> drivers;
  private LiveJobThreads liveJobs;
  private Long actor;
  private Long agentOwner;
  private Long environmentOwner;
  private Long environment;

  enum Dependency {
    ACTOR,
    AGENT_OWNER,
    ENVIRONMENT_OWNER
  }

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var client = JdbcClient.create(jdbc);
    drivers = List.of(new BuiltinActiveRoots(client), new LocalActiveRoots(client));
    liveJobs = new LiveJobThreads(drivers);
    revocations = new HarnessRevocationQuery(client, liveJobs);
    runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    actor = user("actor");
    agentOwner = user("agent_owner");
    environmentOwner = user("environment_owner");
    environment = environment(environmentOwner);
    eligibility =
        new HarnessExecutionEligibility(
            client,
            EligibilityFixture.access(client, EligibilityFixture.builtinAgents(agentOwner)),
            drivers,
            liveJobs);
  }

  private Long environment(Long owner) {
    var id = nextFixtureId();
    jdbc.update(
        """
        insert into environment (id, owner_user_id, name, registration_token_hash, config)
        values (?, ?, 'fixture', encode(sha256(convert_to(?, 'UTF8')), 'hex'), '{}'::jsonb)
        """,
        id,
        owner,
        id.toString());
    return id;
  }

  @ParameterizedTest
  @EnumSource(Dependency.class)
  void stopsQueuedTurnWithoutDisableEvent(Dependency dependency) {
    var root = seedThreadBaseline(store);
    var agent = agent();
    runtime.submitTurn(
        new TurnCommand.Start(
            root.threadId(),
            actor,
            UUID.randomUUID(),
            root.rootEntryId(),
            null,
            AgentMessage.user("hello"),
            agent,
            new TurnIdentity.Placement(environment, environmentOwner, "/work"),
            TestIds.id(999)),
        AcceptancePreflight.IDENTITY);
    jdbc.update(
        "update user_account set disabled_at = statement_timestamp() where id = ?",
        account(dependency));

    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();

    assertTrue(
        runtime.findThreadState(root.threadId()).orElseThrow().executionControl().isStopped());
    assertTrue(
        store.<Boolean>transaction(tx -> tx.commands().listQueued(root.threadId()).isEmpty()));
  }

  @ParameterizedTest
  @EnumSource(Dependency.class)
  void stopsLeasedTurnOnlyWhileDisabledAndDoesNotReviveIt(Dependency dependency) {
    var old = openTurn();
    disable(account(dependency));
    var healthyCheck = mock(HarnessRuntime.class);
    new HarnessExecutionEligibilitySweep(healthyCheck, eligibility).sweep();
    verify(healthyCheck).stopRevokedTurns(eq(List.of(old)), any(), any());
    verifyNoMoreInteractions(healthyCheck);
    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD,
                        UUID.randomUUID(),
                        Duration.ofMinutes(1),
                        UUID.randomUUID())
                    .orElseThrow());
    assertEquals(old, claim.target().id());

    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();

    var stopped = runtime.findThreadState(old).orElseThrow();
    assertTrue(stopped.executionControl().isStopped());
    assertEquals(
        TurnEndReason.ACCESS_REVOKED,
        store.transaction(
            tx ->
                ((StopPayload) tx.entries().find(stopped.headEntryId()).orElseThrow().payload())
                    .reason()));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().lockClaimed(claim).isEmpty()));
    restore(account(dependency));
    var restored = openTurn();
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertTrue(runtime.findThreadState(old).orElseThrow().executionControl().isStopped());
    assertFalse(runtime.findThreadState(restored).orElseThrow().executionControl().isStopped());
  }

  // Capture the async callback so direct invocation still observes revoked-turn behavior.
  @Test
  void delayedDisableEventKeepsBothTurnsAfterRecovery() {
    var old = openTurn();
    disableAndRestore(actor);
    var root = openTurn();
    var dispatcher = mock(PostCommitDispatcher.class);
    doAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(1).run();
              return null;
            })
        .when(dispatcher)
        .submit(any(), any());
    var listener =
        new HarnessAccessRevocationListener(runtime, revocations, eligibility, dispatcher);

    listener.onAccessRevoked(new PlatformAccessRevokedEvent.UserDisabled(actor));

    assertFalse(runtime.findThreadState(old).orElseThrow().executionControl().isStopped());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  @Test
  void unrelatedAccountTransitionDoesNotSelectRoot() {
    openTurn();
    disableAndRestore(user("other"));
    var healthyCheck = mock(HarnessRuntime.class);
    new HarnessExecutionEligibilitySweep(healthyCheck, eligibility).sweep();
    verifyNoMoreInteractions(healthyCheck);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void copyUsesCurrentShareUntilRevocationIsRecorded(boolean source) {
    var client = JdbcClient.create(jdbc);
    var revoked = new HashSet<Long>();
    var access =
        EligibilityFixture.access(client, EligibilityFixture.builtinAgents(agentOwner), revoked);
    var eligibility = new HarnessExecutionEligibility(client, access, drivers, liveJobs);
    var ledger =
        new PostgresqlEnvOperationLedger(
            store, client, () -> new DriverRegistry(new FakeAgentDriver("builtin")), access);
    Long extra = environment(user("other_endpoint"));
    Long from = source ? extra : environment;
    Long to = source ? environment : extra;
    Long root = openTurn(false);
    var old = registerCopy(root, to, from);
    assertTrue(ledger.authorized(old.executionId()).isPresent());
    revoked.add(extra);
    assertTrue(ledger.authorized(old.executionId()).isEmpty());
    assertTrue(ledger.visible(old.executionId()).isEmpty());
    revoked.remove(extra);
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertTrue(ledger.authorized(old.executionId()).isPresent());
    assertTrue(ledger.visible(old.executionId()).isPresent());
    revoked.add(extra);
    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();
    assertNotNull(
        store
            .readSnapshot(tx -> tx.exits().find(old.executionId()).orElseThrow())
            .accessRevokedAt());
    revoked.remove(extra);
    assertTrue(ledger.authorized(old.executionId()).isEmpty());
    var fresh = registerCopy(root, to, from);
    assertTrue(ledger.authorized(fresh.executionId()).isPresent());
    assertTrue(ledger.visible(fresh.executionId()).isPresent());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  @Test
  void marksSurvivingCopyWithoutStoppingAuthorizedTurn() {
    Long copyOwner = user("copy_source");
    Long copySource = environment(copyOwner);
    Long root = openTurn(false);
    var copy = registerCopy(root, environment, copySource);
    store.transaction(
        tx -> {
          tx.threads().lock(root).orElseThrow();
          for (Long execution : List.of(copy.parentExecutionId(), copy.executionId())) {
            tx.exits().abandon(tx.exits().find(execution).orElseThrow(), tx.now()).orElseThrow();
          }
          return null;
        });
    disable(copyOwner);

    new HarnessExecutionEligibilitySweep(runtime, eligibility).sweep();

    assertNotNull(
        store
            .readSnapshot(tx -> tx.exits().find(copy.executionId()).orElseThrow())
            .accessRevokedAt());
    assertFalse(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "OPEN",
        "CONTINUATION",
        "QUEUED",
        "WAITING",
        "EXIT_PENDING",
        "STOPPED",
        "COMPACTING",
        "COMPACTED_CONTINUATION",
        "COMPACTED_QUEUED",
        "NATIVE_LAUNCH",
        "NATIVE_ENDED",
        "NATIVE_ENDED_EXIT_PENDING",
        "NATIVE_ENDED_QUEUED",
        "NATIVE_FORK_QUEUED"
      })
  void sqlAndRuntimeResolveTheSameExecutionIdentity(String state) {
    var root = openTurn(false);
    var identity = runtime.findActiveThreadTurn(root).orElseThrow();
    if (!state.equals("OPEN")) {
      store.transaction(
          tx -> {
            var start = endTurn(tx, root, state.equals("CONTINUATION"));
            if (state.equals("EXIT_PENDING")) {
              ExecutionExitLedger.register(
                  tx,
                  tx.nextId(),
                  root,
                  tx.nextId(),
                  1,
                  UUID.randomUUID(),
                  ExecutionExitKind.LOCAL_EXECUTION,
                  null,
                  EnvironmentId.of(environment),
                  start);
            }
            if (state.equals("STOPPED")) {
              var current = tx.threads().find(root).orElseThrow();
              tx.threads()
                  .update(
                      StoreTestSupport.withReservedSequences(
                          current, 1, ThreadExecutionControl.STOPPED, tx.now()));
            }
            if (state.startsWith("NATIVE")) {
              appendNative(tx, root, identity, state);
            }
            if (state.startsWith("COMPACT")) {
              appendCompaction(
                  tx,
                  root,
                  identity,
                  !state.equals("COMPACTING"),
                  state.equals("COMPACTED_CONTINUATION")
                      ? CompactionTrigger.THRESHOLD
                      : CompactionTrigger.USER_REQUEST);
            }
            return null;
          });
    }
    if (state.endsWith("QUEUED") || state.equals("WAITING")) {
      var child = state.equals("WAITING") ? seedThreadBaseline(store).threadId() : root;
      store.transaction(
          tx -> {
            var thread = tx.threads().lock(child).orElseThrow();
            var sequence = thread.nextCommandSequence();
            tx.threads()
                .update(
                    StoreTestSupport.withReservedSequences(
                        thread, 1, thread.executionControl(), tx.now()));
            TurnIdentity childInputIdentity =
                state.equals("QUEUED")
                    ? identity
                    : new TurnIdentity(
                        tx.nextId(),
                        identity.actorId(),
                        identity.spaceId(),
                        identity.agent(),
                        identity.placement(),
                        identity.delegationPath());
            tx.commands()
                .insert(
                    List.of(
                        new ThreadCommand(
                            child,
                            sequence,
                            new UserMessageCommandPayload(
                                AgentMessage.user("input"), childInputIdentity, null, null),
                            UUID.randomUUID(),
                            "0".repeat(64),
                            null,
                            null,
                            null,
                            tx.now())));
            if (state.equals("WAITING")) {
              tx.joins()
                  .insert(
                      new ThreadJoin(
                          tx.nextId(),
                          root,
                          child,
                          sequence,
                          null,
                          null,
                          null,
                          tx.now(),
                          tx.now(),
                          JoinDelivery.NOTIFY_PARENT,
                          "Agent task",
                          null));
            }
            return null;
          });
    }
    var sql =
        "with recursive candidate_threads as (select id, session_id, root_thread_id, head_entry_id, execution_control from harness_thread where id = :thread), "
            + revocations.activeTurns
            + " select turn_ref from active";
    var actualRef =
        JdbcClient.create(jdbc)
            .sql(sql)
            .param("thread", root)
            .query(String.class)
            .optional()
            .orElse(null);
    TurnIdentity actual =
        actualRef == null
            ? null
            : JdbcClient.create(jdbc)
                .sql(
                    "select "
                        + TurnAuthorizationStore.selectColumns("", "")
                        + " from harness_control_authorization where control_id = :id")
                .param("id", Long.valueOf(actualRef))
                .query(TurnAuthorizationStore.ROW)
                .optional()
                .orElseThrow();
    var expected =
        store.transaction(
            tx ->
                RevocationIdentityTestAccess.read(
                    tx,
                    tx.threads().find(root).orElseThrow(),
                    new DriverRegistry(new FakeAgentDriver("builtin"))));
    assertEquals(expected, actual, state);
    if (state.equals("NATIVE_ENDED")) {
      assertNull(actual, state);
    } else if (state.startsWith("COMPACT") || state.startsWith("NATIVE")) {
      assertNotNull(actual, state);
      assertEquals(state.endsWith("QUEUED"), !identity.controlId().equals(actual.controlId()));
    }
  }

  @Test
  void revocationShortlistUsesAuthorizationAndReferenceIndexes() {
    var root = openTurn(false);
    var start = runtime.findThreadState(root).orElseThrow().headEntryId();
    Long otherActor = nextFixtureId();
    jdbc.update(
        "insert into user_account(id,username,password_hash,role) values (?,?,'test-hash','USER') on conflict (id) do nothing",
        otherActor,
        "u" + otherActor.toString());
    jdbc.update(
        """
        insert into harness_control_authorization (
            control_id, session_id, thread_id, actor_id, space_id, agent_id, agent_owner_id, driver_id,
            environment_id, environment_owner_id, cwd, delegation_path)
        select 900000 + row_number() over (), a.session_id, a.thread_id, cast(? as bigint), a.space_id, a.agent_id,
            a.agent_owner_id, a.driver_id, a.environment_id, a.environment_owner_id, a.cwd,
            a.delegation_path
        from harness_control_authorization a cross join generate_series(1, 4000)
        limit 4000
        """,
        otherActor.toString());
    jdbc.update(
        """
        insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
        select 910000 + generate_series, session_id, parent_entry_id, kind,
            jsonb_set(payload, '{identity}', to_jsonb((900000 + generate_series)::text)), path_turn_count, path_tool_call_count
        from harness_entry cross join generate_series(1, 4000) where id = ?
        """,
        start);
    jdbc.execute("analyze harness_entry");
    jdbc.execute("analyze harness_control_authorization");
    var query =
        revocations
            .select
            .replace(":shortlist", "(actor_id = '" + actor + "'::bigint)")
            .replace(":remoteIds", "'{}'::bigint[]");
    var plan =
        store.transaction(
            tx -> {
              jdbc.execute("set local enable_seqscan = off");
              return String.join("\n", jdbc.queryForList("explain " + query, String.class));
            });
    assertTrue(plan.contains("idx_harness_control_authorization_actor"), plan);
  }

  /** Every revocation evaluates these lookups; without index conditions they read whole tables. */
  @Test
  void revocationFindsTurnEndsAndWaitingLocalTurnsThroughTheirIndexes() {
    var start = runtime.findThreadState(openTurn(false)).orElseThrow().headEntryId();
    jdbc.update(
        """
        insert into harness_entry(id, session_id, parent_entry_id, kind, payload, path_turn_count, path_tool_call_count)
        select 920000 + generate_series, session_id, id, 'TURN_END',
            jsonb_build_object('turnStartEntryId', (930000 + generate_series)::text, 'reason', 'COMPLETED', 'continueModel', false),
            path_turn_count, path_tool_call_count
        from harness_entry cross join generate_series(1, 4000) where id = ?
        """,
        start);
    jdbc.execute("analyze harness_entry");
    var query =
        revocations
            .select
            .replace(":shortlist", "(actor_id = '" + actor + "'::bigint)")
            .replace(":remoteIds", "'{}'::bigint[]");
    var plan =
        store.transaction(
            tx -> {
              jdbc.execute("set local enable_seqscan = off");
              return String.join("\n", jdbc.queryForList("explain " + query, String.class));
            });
    assertTrue(plan.contains("idx_harness_entry_turn_end_start"), plan);
    assertTrue(plan.contains("idx_local_execution_thread_open"), plan);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ACTOR", "AGENT_SHARE", "ENVIRONMENT"})
  void revokingWaitingExecutionStopsItsChild(String kind) {
    var space = nextFixtureId();
    var root = openTurn(false, space);
    var identity = runtime.findActiveThreadTurn(root).orElseThrow();
    var child =
        store.transaction(
            tx -> {
              endTurn(tx, root, false);
              var session = tx.nextId();
              var childId = tx.nextId();
              var head = tx.nextId();
              tx.sessions().insert(StoreTestSupport.session(session));
              tx.entries().insert(StoreTestSupport.rootEntry(head, session));
              var base =
                  StoreTestSupport.threadState(childId, session, head, 1, 0, tx.now(), tx.now());
              tx.threads()
                  .insert(
                      new ThreadState(
                          childId,
                          session,
                          root,
                          head,
                          null,
                          base.name(),
                          root,
                          null,
                          ThreadKind.SUBAGENT,
                          base.maxOutputTokens(),
                          base.executionControl(),
                          0,
                          2,
                          base.version(),
                          base.createdAt(),
                          base.updatedAt()));
              TurnIdentity childIdentity =
                  new TurnIdentity(
                      tx.nextId(),
                      identity.actorId(),
                      identity.spaceId(),
                      identity.agent(),
                      identity.placement(),
                      identity.delegationPath());
              tx.commands()
                  .insert(
                      List.of(
                          new ThreadCommand(
                              childId,
                              1,
                              new UserMessageCommandPayload(
                                  AgentMessage.user("child"), childIdentity, null, null),
                              UUID.randomUUID(),
                              "0".repeat(64),
                              null,
                              null,
                              null,
                              tx.now())));
              tx.joins()
                  .insert(
                      new ThreadJoin(
                          tx.nextId(),
                          root,
                          childId,
                          1,
                          null,
                          null,
                          null,
                          tx.now(),
                          tx.now(),
                          JoinDelivery.NOTIFY_PARENT,
                          "Agent task",
                          null));
              return childId;
            });
    assertEquals("WAITING", runtime.getThreadSnapshot(root).runtimeStatus().name());
    assertFalse(runtime.isTreeConverged(root));
    var dependencies =
        switch (kind) {
          case "ACTOR" -> RevokedDependencies.account(actor, List.of());
          case "AGENT_SHARE" -> RevokedDependencies.share(
              new DirectShareRevoked(
                  AssetType.AGENT, identity.agent().agentId(), agentOwner, actor));
          case "ENVIRONMENT" -> RevokedDependencies.asset(true, environment);
          default -> throw new IllegalArgumentException(kind);
        };
    var selection = revocations.select(dependencies);
    assertTrue(selection.roots().contains(root));
    runtime.stopRevokedTurns(selection.roots(), dependencies::matches, (turn, fact) -> false);
    assertTrue(runtime.findThreadState(root).orElseThrow().executionControl().isStopped());
    assertTrue(runtime.findThreadState(child).orElseThrow().executionControl().isStopped());
  }

  enum FrozenDependency {
    ACTOR,
    AGENT_OWNER,
    ENVIRONMENT,
    EXECUTING_AGENT,
    DELEGATING_AGENT,
    LAST_DELEGATION,
    EARLIER_DELEGATION,
    SPACE_MEMBER,
    SHARED_ROOT_AGENT,
    SHARED_ENVIRONMENT
  }

  /** 开放回合冻结的任何一项依赖失效都必须选中它；不依赖该事实的回合不受影响。 */
  @ParameterizedTest
  @EnumSource(FrozenDependency.class)
  void selectsOpenTurnThroughEveryFrozenDependency(FrozenDependency dependency) {
    var space = nextFixtureId();
    var rootAgent = nextFixtureId();
    var parentAgent = nextFixtureId();
    var agent = new TurnIdentity.AgentRef(nextFixtureId(), agentOwner, "builtin");
    var root = seedThreadBaseline(store).threadId();
    var unrelated = seedThreadBaseline(store).threadId();
    var other = user("other");
    store.transaction(
        tx -> {
          tx.threads().lockTree(root);
          startTurn(
              tx,
              root,
              actor,
              space,
              agent,
              new TurnIdentity.Placement(environment, environmentOwner, "/work"),
              List.of(rootAgent, parentAgent));
          return null;
        });
    store.transaction(
        tx -> {
          tx.threads().lockTree(unrelated);
          startTurn(
              tx,
              unrelated,
              other,
              nextFixtureId(),
              new TurnIdentity.AgentRef(nextFixtureId(), other, "builtin"),
              null,
              List.of());
          return null;
        });

    var selection =
        revocations.select(
            switch (dependency) {
              case ACTOR -> RevokedDependencies.account(actor, List.of());
              case AGENT_OWNER -> RevokedDependencies.account(agentOwner, List.of());
              case ENVIRONMENT -> RevokedDependencies.asset(true, environment);
              case EXECUTING_AGENT -> RevokedDependencies.asset(false, agent.agentId());
              case DELEGATING_AGENT -> RevokedDependencies.asset(false, parentAgent);
              case LAST_DELEGATION -> RevokedDependencies.delegation(
                  agentOwner, parentAgent, List.of(agent.agentId()));
              case EARLIER_DELEGATION -> RevokedDependencies.delegation(
                  agentOwner, rootAgent, List.of(parentAgent));
              case SPACE_MEMBER -> RevokedDependencies.space(space, actor);
              case SHARED_ROOT_AGENT -> RevokedDependencies.share(
                  new DirectShareRevoked(AssetType.AGENT, rootAgent, agentOwner, actor));
              case SHARED_ENVIRONMENT -> RevokedDependencies.share(
                  new DirectShareRevoked(
                      AssetType.ENVIRONMENT, environment, environmentOwner, actor));
            });

    assertEquals(new HarnessRevocationQuery.Selection(Set.of(root), Set.of()), selection);
  }

  @ParameterizedTest
  @EnumSource(
      value = CompactionTrigger.class,
      names = {"OVERFLOW", "USER_REQUEST"})
  void selectsSettledCompactionOnlyWhileItsContinuationIsPending(CompactionTrigger trigger) {
    var root = openTurn(false);
    var identity = runtime.findActiveThreadTurn(root).orElseThrow();
    boolean continues = trigger == CompactionTrigger.OVERFLOW;
    store.transaction(
        tx -> {
          var thread = tx.threads().lock(root).orElseThrow();
          Long start = thread.headEntryId();
          Long parent = start;
          for (EntryPayload payload :
              List.of(
                  StoreTestSupport.userMessagePayload(),
                  new AssistantErrorPayload(
                      new AssistantError(ProviderErrorKind.CONTEXT_LIMIT.name(), "context limit"),
                      null),
                  new TurnEndPayload(
                      start, TurnEndOutcome.FAILED, false, TurnEndReason.TURN_FAILED))) {
            Long entry = tx.nextId();
            tx.entries().insert(new Entry(entry, thread.sessionId(), parent, payload, tx.now()));
            parent = entry;
          }
          tx.threads().update(thread.advanceHead(parent, tx.now()));
          appendCompaction(tx, root, identity, true, trigger);
          if (continues) {
            tx.work().request(new WorkTarget(WorkTargetType.THREAD, root));
          }
          return null;
        });

    assertEquals(
        new HarnessRevocationQuery.Selection(continues ? Set.of(root) : Set.of(), Set.of()),
        revocations.select(RevokedDependencies.account(actor, List.of())));
  }

  /** 已放弃等待的执行可能仍在运行；即使同一会话已由他人开始新回合，原回合失权时仍要选中它。 */
  @Test
  void selectsAbandonedExecutionOutlivingItsTurn() {
    var space = nextFixtureId();
    var root = openTurn(false, space);
    var next = user("next");
    store.transaction(
        tx -> {
          tx.threads().lockTree(root);
          var start = endTurn(tx, root, false);
          var execution =
              ExecutionExitLedger.register(
                  tx,
                  tx.nextId(),
                  root,
                  tx.nextId(),
                  1,
                  UUID.randomUUID(),
                  ExecutionExitKind.LOCAL_EXECUTION,
                  null,
                  EnvironmentId.of(environment),
                  start);
          tx.exits().abandon(execution, tx.now()).orElseThrow();
          startTurn(
              tx,
              root,
              next,
              space,
              new TurnIdentity.AgentRef(nextFixtureId(), next, "builtin"),
              null,
              List.of());
          return null;
        });

    assertEquals(
        new HarnessRevocationQuery.Selection(Set.of(root), Set.of()),
        revocations.select(RevokedDependencies.account(actor, List.of())));
  }

  /** 受管复制依赖目标与来源两个环境；回合本身未使用它们时，只选中这次操作。 */
  @Test
  void selectsRemoteCopyByDestinationAndSource() {
    var space = nextFixtureId();
    var root = openTurn(false, space);
    var destination = environment(user("destination"));
    var source = environment(user("source"));
    var copy = registerCopy(root, destination, source).executionId();

    var selected = new HarnessRevocationQuery.Selection(Set.of(root), Set.of(copy));
    assertEquals(selected, revocations.select(RevokedDependencies.asset(true, destination)));
    assertEquals(selected, revocations.select(RevokedDependencies.asset(true, source)));
    assertEquals(
        new HarnessRevocationQuery.Selection(Set.of(), Set.of()),
        revocations.select(RevokedDependencies.asset(true, nextFixtureId())));
  }

  private void disableAndRestore(Long userId) {
    disable(userId);
    restore(userId);
  }

  private void disable(Long userId) {
    jdbc.update(
        """
        update user_account set disabled_at = '2025-01-02T00:00:00Z',
            authorization_epoch = nextval('studio_authorization_epoch') where id = ?
        """,
        userId);
  }

  private void restore(Long userId) {
    jdbc.update(
        "update user_account set reenabled_at = disabled_at, disabled_at = null where id = ?",
        userId);
  }

  private Long openTurn() {
    return openTurn(true);
  }

  private Long openTurn(boolean work) {
    return openTurn(work, null);
  }

  private Long openTurn(boolean work, Long space) {
    var root = seedThreadBaseline(store);
    var agent = agent();
    store.transaction(
        tx -> {
          tx.threads().lockTree(root.threadId());
          startTurn(
              tx,
              root.threadId(),
              actor,
              space == null ? TestIds.id(999) : space,
              agent,
              new TurnIdentity.Placement(environment, environmentOwner, "/work"),
              List.of());
          if (work) {
            tx.work().request(new WorkTarget(WorkTargetType.THREAD, root.threadId()));
          }
          return null;
        });
    return root.threadId();
  }

  private static void startTurn(
      HarnessStore.Transaction tx,
      Long root,
      Long turnActor,
      Long space,
      TurnIdentity.AgentRef agent,
      TurnIdentity.Placement placement,
      List<Long> delegationPath) {
    var thread = tx.threads().lock(root).orElseThrow();
    var identity =
        new TurnIdentity(tx.nextId(), turnActor, space, agent, placement, delegationPath);
    var start =
        new Entry(
            tx.nextId(),
            thread.sessionId(),
            thread.headEntryId(),
            TurnStartPayload.execution(
                TurnStartReason.INPUT, new BranchSettings(agent.agentId(), null), root, identity),
            SAME_MILLISECOND);
    tx.entries().insert(start);
    tx.threads().update(thread.advanceHead(start.id(), tx.now()));
  }

  /** 追加未进入模型回合的原生启动；FORK 状态模拟复制历史中不带身份、属于其他 Thread 的终止事实。 */
  private void appendNative(
      HarnessStore.Transaction tx, Long root, TurnIdentity identity, String state) {
    var thread = tx.threads().lock(root).orElseThrow();
    boolean fork = state.equals("NATIVE_FORK_QUEUED");
    Long owner = fork ? tx.nextId() : root;
    TurnIdentity anchor = fork ? null : identity;
    Long launch = tx.nextId();
    tx.entries()
        .insert(
            new Entry(
                launch,
                thread.sessionId(),
                thread.headEntryId(),
                new NativeLaunchPayload(
                    anchor,
                    new BranchSettings(identity.agent().agentId(), null),
                    owner,
                    List.of(AgentMessage.user("native input"))),
                tx.now()));
    Long head = launch;
    if (!state.equals("NATIVE_LAUNCH")) {
      head = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  head,
                  thread.sessionId(),
                  launch,
                  new NativeTerminalPayload(anchor, owner, NativeTerminalStatus.CANCELLED, null),
                  tx.now()));
    }
    tx.threads().update(thread.advanceHead(head, tx.now()));
    if (state.equals("NATIVE_LAUNCH") || state.equals("NATIVE_ENDED_EXIT_PENDING")) {
      ExecutionExitLedger.register(
          tx,
          tx.nextId(),
          root,
          tx.nextId(),
          1,
          UUID.randomUUID(),
          ExecutionExitKind.LOCAL_EXECUTION,
          null,
          EnvironmentId.of(environment),
          launch);
    }
  }

  /** 在已闭合回合之后追加压缩区间；可选择只打开、或以给定续写义务闭合。 */
  private static void appendCompaction(
      HarnessStore.Transaction tx,
      Long root,
      TurnIdentity identity,
      boolean closed,
      CompactionTrigger trigger) {
    var thread = tx.threads().lock(root).orElseThrow();
    Long start = tx.nextId();
    boolean continueModel = trigger != CompactionTrigger.USER_REQUEST;
    tx.entries()
        .insert(
            new Entry(
                start,
                thread.sessionId(),
                thread.headEntryId(),
                new CompactionStartPayload(
                    CompactionStart.pending(trigger, thread.headEntryId()),
                    new BranchSettings(identity.agent().agentId(), null),
                    root,
                    identity),
                tx.now()));
    Long head = start;
    if (closed) {
      Long summary = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  summary,
                  thread.sessionId(),
                  start,
                  new CompactionPayload("summary", null),
                  tx.now()));
      head = tx.nextId();
      tx.entries()
          .insert(
              new Entry(
                  head,
                  thread.sessionId(),
                  summary,
                  new CompactionEndPayload(start, TurnEndOutcome.COMPLETED, continueModel, null),
                  tx.now()));
    }
    tx.threads().update(thread.advanceHead(head, tx.now()));
  }

  /** 以一条输入和一条回复结束当前回合，返回该回合的 TURN_START。 */
  private static Long endTurn(HarnessStore.Transaction tx, Long root, boolean continueModel) {
    var thread = tx.threads().lock(root).orElseThrow();
    Long start = thread.headEntryId();
    Long parent = start;
    for (EntryPayload payload :
        List.of(
            StoreTestSupport.userMessagePayload(),
            StoreTestSupport.assistantPayload(),
            new TurnEndPayload(start, TurnEndOutcome.COMPLETED, continueModel, null))) {
      Long entry = tx.nextId();
      tx.entries().insert(new Entry(entry, thread.sessionId(), parent, payload, tx.now()));
      parent = entry;
    }
    tx.threads().update(thread.advanceHead(parent, tx.now()));
    return start;
  }

  /** 登记开放回合发起的一次受管复制，返回其 REMOTE 执行。 */
  private ExecutionExitFact registerCopy(Long root, Long destination, Long copySource) {
    var copy =
        store.transaction(
            tx -> {
              Long start = tx.threads().lock(root).orElseThrow().headEntryId();
              var source =
                  ExecutionExitLedger.register(
                      tx,
                      tx.nextId(),
                      root,
                      tx.nextId(),
                      1,
                      UUID.randomUUID(),
                      ExecutionExitKind.LOCAL_EXECUTION,
                      null,
                      EnvironmentId.of(environment),
                      start);
              return ExecutionExitLedger.register(
                  tx,
                  tx.nextId(),
                  root,
                  source.invocationId(),
                  source.attempt(),
                  source.ownerLeaseToken(),
                  ExecutionExitKind.REMOTE,
                  source.executionId(),
                  EnvironmentId.of(destination),
                  start);
            });
    jdbc.update(
        """
        insert into harness_env_operation_exit(execution_id, kind, source_execution_id,
            control_id, copy_from_environment_id, receipt_environment_id,
            receipt_daemon_instance_id, probe_until, next_probe_at, request_key, request_hash)
        values (?, 'COPY', ?, ?, ?, ?, ?, now(), now(), gen_random_uuid(), repeat('a',64))
        """,
        copy.executionId(),
        copy.parentExecutionId(),
        store.<Long>readSnapshot(
            tx ->
                ((TurnStartPayload)
                        tx.entries().find(copy.turnStartEntryId()).orElseThrow().payload())
                    .identity()
                    .controlId()),
        copySource,
        destination,
        UUID.randomUUID());
    return copy;
  }

  private TurnIdentity.AgentRef agent() {
    return store.transaction(
        tx -> new TurnIdentity.AgentRef(nextFixtureId(), agentOwner, "builtin"));
  }

  private Long user(String username) {
    var id = nextFixtureId();
    jdbc.update(
        "insert into user_account(id, username, password_hash, role) values (?, ?, 'test', 'USER')",
        id,
        username);
    return id;
  }

  private Long account(Dependency dependency) {
    return switch (dependency) {
      case ACTOR -> actor;
      case AGENT_OWNER -> agentOwner;
      case ENVIRONMENT_OWNER -> environmentOwner;
    };
  }
}
