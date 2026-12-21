package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedTurnBaseline;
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
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.StopCommand;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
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
    UUID cut =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(source.threadId(), UUID.randomUUID(), 0)))
            .thread()
            .headEntryId();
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
    var fork =
        runtime.createForkedSession(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "fork",
            source.threadId(),
            cut,
            id -> {},
            (session, entries) -> assertEquals(3, entries.size()));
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

    runtime.deleteThread(
        source.threadId(),
        null,
        (session, removed, retained) -> {
          throw new AssertionError("branch protects the shared path");
        });
    assertFalse(runtime.findThreadSessionId(source.threadId()).isPresent());
    assertEquals(
        stoppedBranch.headEntryId(),
        runtime.getThreadSnapshot(branch.id(), null).thread().headEntryId());
    runtime.deleteThread(
        branch.id(),
        null,
        (session, removed, retained) -> {
          assertEquals(source.sessionId(), session);
          assertEquals(branchPath.entries().size() - 1, removed.size());
          assertEquals(List.of(source.rootEntryId()), retained.stream().map(e -> e.id()).toList());
        });
    assertEquals(
        fork.headEntryId(), runtime.getThreadSnapshot(fork.id(), null).thread().headEntryId());
  }

  @Test
  void forkCreationReplayReturnsCurrentRowsWithoutSourceOrCopySideEffects() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime =
        new HarnessRuntime(store, new DriverRegistry(new FakeAgentDriver("builtin")), () -> null);
    var source = seedThreadBaseline(store);
    UUID cut =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(source.threadId(), UUID.randomUUID(), 0)))
            .thread()
            .headEntryId();
    UUID forkId = UUID.randomUUID();
    UUID forkSession = UUID.randomUUID();
    var fork =
        runtime.createForkedSession(
            forkSession, forkId, "fork", source.threadId(), cut, id -> {}, (id, entries) -> {});
    runtime.deleteThread(source.threadId(), null, (id, removed, retained) -> {});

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
    UUID cut =
        runtime
            .stopTurn(
                TurnControlCommands.stop(
                    runtime, new StopCommand(source.threadId(), UUID.randomUUID(), 0)))
            .thread()
            .headEntryId();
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
  void openTurnRejectsBothDeletionEntrypointsBeforeCleanup() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime = new HarnessRuntime(store, new DriverRegistry(), () -> null);
    var source = seedTurnBaseline(store);
    assertThrows(
        DomainException.class,
        () ->
            runtime.deleteThread(
                source.threadId(),
                null,
                (id, removed, retained) -> {
                  throw new AssertionError();
                }));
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
    HarnessRuntime runtime = new HarnessRuntime(store, new DriverRegistry(), () -> null);
    var root = seedThreadBaseline(store);
    var exit =
        store.transaction(
            tx -> {
              tx.threads().lock(root.threadId()).orElseThrow();
              return tx.exits()
                  .register(
                      new ExecutionExitFact(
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
        () -> runtime.deleteThread(root.threadId(), null, (id, removed, retained) -> {}));
    store.transaction(
        tx -> {
          tx.threads().lock(root.threadId()).orElseThrow();
          return tx.exits().confirm(exit, ExecutionExitState.STUDIO_EXITED, tx.now());
        });
    runtime.deleteThread(root.threadId(), null, (id, removed, retained) -> {});
    assertTrue(runtime.findThreadSessionId(root.threadId()).isEmpty());
  }

  @Test
  void abandonedExitAllowsRecoveryButBlocksDeepDeletionUntilConfirmed() {
    HarnessStore store = PostgresqlHarnessStoreFixture.resetAndCreate();
    HarnessRuntime runtime = new HarnessRuntime(store, new DriverRegistry(), () -> null);
    var root = seedThreadBaseline(store);
    var exit =
        store.transaction(
            tx -> {
              tx.threads().lock(root.threadId()).orElseThrow();
              var registered =
                  tx.exits()
                      .register(
                          new ExecutionExitFact(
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
        () -> runtime.deleteThread(root.threadId(), null, (id, removed, retained) -> {}));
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
    var settings = branchSettings();
    var agent =
        new TurnIdentity.AgentSnapshot(new UUID(4, 1), ACTOR, "3", "builtin", settings, "{}");
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new OpeningTurn(
        ACTOR,
        UUID.randomUUID(),
        null,
        message,
        agent,
        new TurnIdentity.Placement(new UUID(4, 2), "/test"),
        "test-grant");
  }
}
