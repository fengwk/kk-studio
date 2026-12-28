package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T2;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T3;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.T4;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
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
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitFixtures;
import fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.Baseline;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

class PostgresqlIdleExecutionIntegrationTest {
  private static final UUID ACTOR = new UUID(1, 1);

  @Test
  void branchSharesCutForkCopiesItAndDeletingSourcePreservesSurvivors() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource())
        .update(
            "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, source);
    assertThrows(
        DomainException.class,
        () ->
            runtime.createExecutionBranch(
                source.threadId(),
                null,
                source.rootEntryId(),
                UUID.randomUUID(),
                "invalid",
                opening("invalid"),
                AcceptancePreflight.IDENTITY));
    UUID branchId = UUID.randomUUID();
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
            UUID.randomUUID(),
            UUID.randomUUID(),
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
    List<UUID> sourcePathIds = sourcePath.entries().stream().map(entry -> entry.id()).toList();
    List<UUID> branchPathIds = branchPath.entries().stream().map(entry -> entry.id()).toList();
    assertEquals(sourcePathIds, branchPathIds.subList(0, sourcePathIds.size()));
  }

  @Test
  void forkCreationReplayReturnsCurrentRowsWithoutSourceOrCopySideEffects() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, source);
    UUID forkId = UUID.randomUUID();
    UUID forkSession = UUID.randomUUID();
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
                        UUID.randomUUID(),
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
            "insert into studio_user (id, username, password_hash, role) values (?, 'actor', 'x', 'USER')",
            ACTOR);
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    UUID cut = appendClosedInputTurn(store, source);
    UUID branchId = UUID.randomUUID();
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
    UUID forkSessionId = UUID.randomUUID();
    var fork =
        runtime.createForkedSession(
            forkSessionId,
            UUID.randomUUID(),
            "fork",
            source.threadId(),
            cut,
            id -> {},
            (id, entries) -> {});
    UUID forkHeadId = fork.headEntryId();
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
                          UUID.randomUUID(),
                          root.threadId(),
                          UUID.randomUUID(),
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
                              UUID.randomUUID(),
                              root.threadId(),
                              UUID.randomUUID(),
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
        new TurnIdentity.Placement(new UUID(4, 2), new UUID(0L, 998L), "/test"),
        new UUID(0L, 999L));
  }

  private static UUID appendClosedInputTurn(HarnessStore store, Baseline baseline) {
    return store.transaction(
        tx -> {
          var thread = tx.threads().lock(baseline.threadId()).orElseThrow();
          UUID startId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      baseline.sessionId(),
                      baseline.rootEntryId(),
                      resolvedTurnStartPayload(baseline.threadId()),
                      T1));
          UUID userId = tx.nextId();
          tx.entries()
              .insert(new Entry(userId, baseline.sessionId(), startId, userMessagePayload(), T2));
          UUID assistantId = tx.nextId();
          tx.entries()
              .insert(new Entry(assistantId, baseline.sessionId(), userId, assistantPayload(), T3));
          UUID endId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      baseline.sessionId(),
                      assistantId,
                      new TurnEndPayload(
                          startId, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
                      T4));
          tx.threads().update(thread.advanceHead(endId, T4));
          return endId;
        });
  }
}
