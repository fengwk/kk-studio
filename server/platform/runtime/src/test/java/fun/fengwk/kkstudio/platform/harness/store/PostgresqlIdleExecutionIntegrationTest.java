package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.appendClosedInputTurn;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.siblingRoot;
import static fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessStoreFixture.nextFixtureId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class PostgresqlIdleExecutionIntegrationTest {
  private static final Long ACTOR = TestIds.id(10000L + 1);

  @Test
  void branchSharesCutForkCopiesItAndDeletingSourcePreservesSurvivors() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into user_account (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    Long cut = appendClosedInputTurn(store, source);
    assertThrows(
        DomainException.class,
        () ->
            runtime.createExecutionBranch(
                source.threadId(),
                null,
                source.rootEntryId(),
                nextFixtureId(),
                "invalid",
                opening("invalid"),
                AcceptancePreflight.IDENTITY));
    Long branchId = nextFixtureId();
    var branchReceipt =
        runtime.createExecutionBranch(
            source.threadId(),
            cut,
            null,
            branchId,
            "branch",
            opening("branch"),
            AcceptancePreflight.IDENTITY);
    assertEquals(branchId, branchReceipt.threadId());
    var branch = runtime.getThreadSnapshot(branchId, null).thread();
    assertEquals(source.sessionId(), branch.sessionId());
    assertNull(branch.parentThreadId());
    assertEquals(branch.id(), branch.rootThreadId());
    int expectedCopied = store.readSnapshot(tx -> tx.entries().loadPath(cut).entries().size() - 1);
    var fork =
        runtime.createForkedSession(
            nextFixtureId(),
            nextFixtureId(),
            "fork",
            source.threadId(),
            cut,
            id -> {},
            (session, entries) -> assertEquals(expectedCopied, entries.size()));
    assertEquals("main", fork.name());
    assertNotEquals(cut, fork.headEntryId());

    var stoppedBranch =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(branchId, UUID.randomUUID(), branch.version())))
            .thread();
    assertNotEquals(cut, stoppedBranch.headEntryId());
    var sourcePath = store.transaction(tx -> tx.entries().loadPath(cut));
    var branchPath = store.transaction(tx -> tx.entries().loadPath(stoppedBranch.headEntryId()));
    List<Long> sourcePathIds = sourcePath.entries().stream().map(entry -> entry.id()).toList();
    List<Long> branchPathIds = branchPath.entries().stream().map(entry -> entry.id()).toList();
    assertEquals(sourcePathIds, branchPathIds.subList(0, sourcePathIds.size()));
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        """
        insert into workspace_checkpoint
          (session_id, turn_end_entry_id, thread_id, environment_id, daemon_instance_id)
        values (?, ?, ?, ?, ?)
        """,
        source.sessionId(),
        cut,
        source.threadId(),
        nextFixtureId(),
        UUID.randomUUID());
    assertEquals(
        "WORKSPACE_CHECKPOINT_PENDING",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.deleteBranch(
                        source.sessionId(),
                        source.threadId(),
                        scope -> {
                          throw new AssertionError();
                        },
                        ids -> {}))
            .reason());
    jdbc.update(
        "update workspace_checkpoint set commit_id = ? where turn_end_entry_id = ?",
        "a".repeat(40),
        cut);
    assertEquals(
        "OCCUPIED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.deleteBranch(
                        source.sessionId(),
                        source.threadId(),
                        scope -> {
                          throw DomainException.conflict("OCCUPIED", "Occupied branch");
                        },
                        ids -> {}))
            .reason());
    assertEquals(
        source.threadId(),
        jdbc.queryForObject(
            "select thread_id from workspace_checkpoint where turn_end_entry_id = ?",
            Long.class,
            cut));
    runtime.deleteBranch(
        source.sessionId(),
        source.threadId(),
        scope -> {
          assertFalse(scope.lastBranch());
          assertEquals("main", scope.branchName());
          assertEquals("session-" + source.sessionId(), scope.sessionName());
        },
        ids -> {
          throw new AssertionError();
        });
    assertTrue(runtime.findThreadState(source.threadId()).isEmpty());
    var expectedHistory =
        branchPath.entries().stream()
            .map(
                entry -> {
                  if (entry.payload() instanceof TurnStartPayload start
                      && source.threadId().equals(start.ownerThreadId())) {
                    return new Entry(
                        entry.id(),
                        entry.sessionId(),
                        entry.parentEntryId(),
                        new TurnStartPayload(
                            start.reason(), start.settings(), start.ownerThreadId()),
                        entry.createdAt());
                  }
                  return entry;
                })
            .toList();
    assertEquals(
        expectedHistory,
        store.readSnapshot(tx -> tx.entries().loadPath(stoppedBranch.headEntryId()).entries()));
    assertEquals(
        branchId,
        jdbc.queryForObject(
            "select thread_id from workspace_checkpoint where turn_end_entry_id = ?",
            Long.class,
            cut));
    runtime.deleteBranch(
        source.sessionId(),
        branchId,
        scope -> {
          assertTrue(scope.lastBranch());
          assertEquals("branch", scope.branchName());
        },
        ids -> assertEquals(List.of(source.sessionId()), ids));
    assertTrue(store.<Boolean>readSnapshot(tx -> tx.sessions().find(source.sessionId()).isEmpty()));
    assertTrue(
        store.<Boolean>readSnapshot(tx -> tx.entries().find(fork.headEntryId()).isPresent()));
  }

  @Test
  void deletionRechecksLastBranchAfterWaitingForSiblingCreation() throws Exception {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    var runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    Long privateHead = appendClosedInputTurn(store, source);
    Long sibling = nextFixtureId();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var deletion =
          store.transaction(
              tx -> {
                tx.sessions().lockForUpdate(source.sessionId()).orElseThrow();
                var waiting =
                    executor.submit(
                        () ->
                            runtime.deleteBranch(
                                source.sessionId(),
                                source.threadId(),
                                scope -> assertFalse(scope.lastBranch()),
                                ids -> {
                                  throw new AssertionError();
                                }));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!jdbc.queryForObject(
                    """
            select exists(select 1 from pg_locks where not granted
              and pg_backend_pid() = any(pg_blocking_pids(pid)))
            """,
                    Boolean.class)) {
                  assertTrue(
                      System.nanoTime() < deadline, "deletion must wait for the session lock");
                }
                tx.threads()
                    .insert(siblingRoot(sibling, source.sessionId(), source.rootEntryId(), "new"));
                return waiting;
              });
      deletion.get(10, TimeUnit.SECONDS);
    }
    assertTrue(runtime.findThreadState(sibling).isPresent());
    assertTrue(store.<Boolean>readSnapshot(tx -> tx.entries().find(privateHead).isEmpty()));
  }

  @Test
  void forkCreationReplayReturnsCurrentRowsWithoutSourceOrCopySideEffects() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    Long cut = appendClosedInputTurn(store, source);
    Long forkId = nextFixtureId();
    Long forkSession = nextFixtureId();
    var fork =
        runtime.createForkedSession(
            forkSession, forkId, "fork", source.threadId(), cut, id -> {}, (id, entries) -> {});
    assertEquals(
        "THREAD_ID_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.createForkedSession(
                        forkSession,
                        nextFixtureId(),
                        "fork",
                        source.threadId(),
                        cut,
                        id -> {},
                        (id, entries) -> {}))
            .reason());
    runtime.deleteSessions(List.of(source.sessionId()), ids -> {}, ids -> {});

    assertEquals(
        fork,
        runtime.createForkedSession(
            forkSession,
            forkId,
            "fork",
            source.threadId(),
            cut,
            id -> {},
            (id, entries) -> {
              throw new AssertionError("replay must not retain resources");
            }));

    assertEquals(
        "THREAD_ID_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.createForkedSession(
                        forkSession,
                        forkId,
                        "another name",
                        source.threadId(),
                        cut,
                        id -> {},
                        (id, entries) -> {}))
            .reason());
  }

  @Test
  void sessionDeletionRemovesExecutionBranchAndForkWhilePreservingUnrelatedRoot() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into user_account (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    Long cut = appendClosedInputTurn(store, source);
    Long branchId = nextFixtureId();
    var branchReceipt =
        runtime.createExecutionBranch(
            source.threadId(),
            cut,
            null,
            branchId,
            "branch",
            opening("branch"),
            AcceptancePreflight.IDENTITY);
    var branch = runtime.getThreadSnapshot(branchId, null).thread();
    runtime.stopTurn(
        TurnControlCommands.stop(
            runtime,
            new StopCommand(branchReceipt.threadId(), UUID.randomUUID(), branch.version())));
    Long forkSessionId = nextFixtureId();
    var fork =
        runtime.createForkedSession(
            forkSessionId,
            nextFixtureId(),
            "fork",
            source.threadId(),
            cut,
            id -> {},
            (id, entries) -> {});
    Long forkHeadId = fork.headEntryId();
    var survivor = seedThreadBaseline(store);

    runtime.deleteSessions(List.of(source.sessionId(), forkSessionId), ids -> {}, ids -> {});

    assertTrue(store.<Boolean>transaction(tx -> tx.threads().find(source.threadId()).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.threads().find(branchId).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.threads().find(fork.id()).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(source.sessionId()).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.sessions().find(forkSessionId).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.entries().find(source.rootEntryId()).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.entries().find(cut).isEmpty()));
    assertTrue(store.<Boolean>transaction(tx -> tx.entries().find(forkHeadId).isEmpty()));
    assertTrue(
        store.<Boolean>transaction(tx -> tx.threads().find(survivor.threadId()).isPresent()));
    assertTrue(
        store.<Boolean>transaction(tx -> tx.sessions().find(survivor.sessionId()).isPresent()));
  }

  @Test
  void openTurnRejectsDeletionBeforeCleanup() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedTurnBaseline(store);
    assertEquals(
        "EXECUTION_NOT_SETTLED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.deleteBranch(
                        source.sessionId(),
                        source.threadId(),
                        scope -> {
                          throw new AssertionError();
                        },
                        ids -> {}))
            .reason());
    assertThrows(
        DomainException.class,
        () ->
            runtime.deleteSessions(
                List.of(source.sessionId()),
                ids -> {
                  throw new AssertionError();
                },
                ids -> {
                  throw new AssertionError();
                }));
    assertTrue(runtime.findThreadSessionId(source.threadId()).isPresent());
  }

  @Test
  void unconfirmedExitBlocksAnOtherwiseIdleRootUntilConfirmed() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var root = seedThreadBaseline(store);
    var exit =
        store.transaction(
            tx -> {
              tx.threads().lock(root.threadId()).orElseThrow();
              return tx.exits()
                  .register(
                      ExecutionExitFixtures.fact(
                          nextFixtureId(),
                          root.threadId(),
                          nextFixtureId(),
                          1,
                          UUID.randomUUID(),
                          ExecutionExitKind.DRIVER,
                          null,
                          null,
                          ExecutionExitState.UNCONFIRMED,
                          tx.now(),
                          null,
                          null));
            });
    assertThrows(
        DomainException.class,
        () -> runtime.deleteSessions(List.of(root.sessionId()), ids -> {}, ids -> {}));
    store.transaction(
        tx -> {
          tx.threads().lock(root.threadId()).orElseThrow();
          return tx.exits().confirm(exit, ExecutionExitState.STUDIO_EXITED, tx.now());
        });
    runtime.deleteSessions(List.of(root.sessionId()), ids -> {}, ids -> {});
    assertTrue(runtime.findThreadSessionId(root.threadId()).isEmpty());
  }

  @Test
  void abandonedExitAllowsRecoveryButBlocksDeepDeletionUntilConfirmed() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var root = seedThreadBaseline(store);
    var exit =
        store.transaction(
            tx -> {
              tx.threads().lock(root.threadId()).orElseThrow();
              var registered =
                  tx.exits()
                      .register(
                          ExecutionExitFixtures.fact(
                              nextFixtureId(),
                              root.threadId(),
                              nextFixtureId(),
                              1,
                              UUID.randomUUID(),
                              ExecutionExitKind.DRIVER,
                              null,
                              null,
                              ExecutionExitState.UNCONFIRMED,
                              tx.now(),
                              null,
                              null));
              return tx.exits().abandon(registered, tx.now()).orElseThrow();
            });

    boolean hasUnconfirmed =
        store.transaction(tx -> !tx.exits().loadUnconfirmed(root.threadId()).isEmpty());
    int abandonedCount = store.transaction(tx -> tx.exits().loadAbandoned(root.threadId()).size());
    assertFalse(hasUnconfirmed);
    assertEquals(1, abandonedCount);
    assertThrows(
        DomainException.class,
        () -> runtime.deleteSessions(List.of(root.sessionId()), ids -> {}, ids -> {}));
    assertTrue(runtime.findThreadSessionId(root.threadId()).isPresent());

    store.transaction(
        tx -> {
          tx.threads().lock(root.threadId()).orElseThrow();
          tx.exits().confirm(exit, ExecutionExitState.STUDIO_EXITED, tx.now());
          return null;
        });
    runtime.deleteSessions(List.of(root.sessionId()), ids -> {}, ids -> {});
    assertTrue(runtime.findThreadSessionId(root.threadId()).isEmpty());
  }

  @Test
  void workDueAndLeaseTransitionsArePersistedAcrossTargets() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var busy = seedThreadBaseline(store);
    var idle = seedThreadBaseline(store);
    WorkTarget busyTarget = new WorkTarget(WorkTargetType.THREAD, busy.threadId());
    WorkTarget idleTarget = new WorkTarget(WorkTargetType.THREAD, idle.threadId());
    store.transaction(
        tx -> {
          tx.threads().lock(busy.threadId()).orElseThrow();
          tx.work().request(busyTarget);
          return null;
        });
    var due = store.transaction(tx -> tx.work().find(busyTarget).orElseThrow());
    assertTrue(store.<Boolean>transaction(tx -> !due.availableAt().isAfter(tx.now())));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(idleTarget).isEmpty()));

    var claim =
        store.transaction(
            tx ->
                tx.work()
                    .claimNext(
                        WorkTargetType.THREAD, UUID.randomUUID(), Duration.ofMinutes(1), null)
                    .orElseThrow());
    assertEquals(true, store.transaction(tx -> tx.work().renew(claim, Duration.ofMinutes(2))));
    var leased = store.transaction(tx -> tx.work().find(busyTarget).orElseThrow());
    assertEquals(claim.leaseToken(), leased.leaseToken());
    assertTrue(store.<Boolean>transaction(tx -> leased.leaseUntil().isAfter(tx.now())));

    store.transaction(
        tx -> {
          tx.threads().lock(busy.threadId()).orElseThrow();
          tx.work().reschedule(claim, Duration.ofHours(1));
          return null;
        });
    var delayed = store.transaction(tx -> tx.work().find(busyTarget).orElseThrow());
    assertNull(delayed.leaseToken());
    assertTrue(store.<Boolean>transaction(tx -> delayed.availableAt().isAfter(tx.now())));
    assertTrue(store.<Boolean>transaction(tx -> tx.work().find(idleTarget).isEmpty()));
  }

  private static OpeningTurn opening(String text) {
    var agent = new TurnIdentity.AgentRef(branchSettings().agentId(), ACTOR, "builtin");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        UUID.randomUUID(),
        null,
        message,
        agent,
        new TurnIdentity.Placement(TestIds.id(40002), TestIds.id(998), "/test"),
        TestIds.id(999));
  }
}
