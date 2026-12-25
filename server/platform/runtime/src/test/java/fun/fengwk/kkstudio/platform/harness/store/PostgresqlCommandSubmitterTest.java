package fun.fengwk.kkstudio.platform.harness.store;

import static fun.fengwk.kkstudio.harness.builtin.runtime.store.testing.BuiltinTestTransactions.builtinRegistry;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.branchSettings;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.seedThreadBaseline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.SpawnRequest;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.TurnStopCommand;
import fun.fengwk.kkstudio.harness.api.command.NewThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadRuntimeStatus;
import fun.fengwk.kkstudio.harness.builtin.port.TurnResolver;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.runtime.HarnessRuntime;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessor;
import fun.fengwk.kkstudio.harness.runtime.processor.ThreadProcessorConfig;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class PostgresqlCommandSubmitterTest {

  private static final UUID ACTOR = new UUID(1, 1);
  private static final UUID OTHER_ACTOR = new UUID(1, 2);
  private static final UUID KEY = new UUID(2, 1);

  private HarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = PostgresqlHarnessStoreFixture.resetAndCreate();
    var jdbc = new JdbcTemplate(PostgresqlHarnessStoreFixture.dataSource());
    jdbc.update(
        """
        insert into studio_user (id, username, password_hash, role)
        values (?, 'actor', 'x', 'USER'), (?, 'other-actor', 'x', 'USER')
        """,
        ACTOR,
        OTHER_ACTOR);
    runtime =
        new HarnessRuntime(
            store,
            builtinRegistry(store, (threadId, sessionId, path, prep, preparationJson) -> null),
            () -> new CompactionConfig(20_000));
  }

  /**
   * Concurrent retries run preflight only once and read the same accepted command from PostgreSQL.
   */
  @Test
  void concurrentRetriesReplayOneAcceptanceAndRejectMismatchedActorOrDigest() throws Exception {
    var target = new AcceptCommandsTarget.Thread(seedThreadBaseline(store).threadId());
    var command = submit(target, "message", ACTOR);
    var preflightCalls = new AtomicInteger();
    AcceptancePreflight preflight =
        (session, commands, entries) -> {
          preflightCalls.incrementAndGet();
          return commands;
        };
    var ready = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first =
          executor.submit(
              () -> {
                ready.await(10, TimeUnit.SECONDS);
                return runtime.acceptCommands(command, preflight);
              });
      var second =
          executor.submit(
              () -> {
                ready.await(10, TimeUnit.SECONDS);
                return runtime.acceptCommands(command, preflight);
              });
      AcceptedCommands a = first.get(10, TimeUnit.SECONDS);
      AcceptedCommands b = second.get(10, TimeUnit.SECONDS);
      assertTrue(a.replayed() ^ b.replayed());
      assertEquals(a.acceptedCommands(), b.acceptedCommands());
      assertEquals(ACTOR, b.acceptedCommands().getFirst().submittedBy());
    }
    assertReplayConflict(submit(target, "changed message", ACTOR), preflight);
    assertReplayConflict(submit(target, "message", OTHER_ACTOR), preflight);
    assertEquals(1, preflightCalls.get());
  }

  /**
   * Existing-thread batch replay preserves the original submitter after an empty-root bootstrap.
   */
  @Test
  void internalBatchAcceptsAndReplaysOnlyForOriginalSubmitter() {
    UUID sessionId = new UUID(3, 1);
    UUID threadId = new UUID(3, 2);
    runtime.createSession(
        sessionId,
        threadId,
        "initial session",
        branchSettings(),
        null,
        ignored -> {},
        AcceptancePreflight.IDENTITY);
    var target = new AcceptCommandsTarget.Thread(threadId);
    var command = submit(target, "initial message", ACTOR);
    var accepted = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    var replay = runtime.acceptCommands(command, AcceptancePreflight.IDENTITY);
    assertTrue(replay.replayed());
    assertEquals(accepted.acceptedCommands(), replay.acceptedCommands());
    assertEquals(ACTOR, replay.acceptedCommands().getFirst().submittedBy());
    assertReplayConflict(
        submit(target, "initial message", OTHER_ACTOR), AcceptancePreflight.IDENTITY);
  }

  /** Real root locks serialize two distinct requests; replay skips preflight and CAS. */
  @Test
  void sameIdleHeadAllowsOnlyOneNewStart() throws Exception {
    var root = seedThreadBaseline(store);
    var a = start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "first");
    var b = start(root.threadId(), root.rootEntryId(), ACTOR, new UUID(2, 2), "second");
    var ready = new CyclicBarrier(2);
    try (var executor = Executors.newFixedThreadPool(2)) {
      var first = executor.submit(() -> compete(a, ready));
      var second = executor.submit(() -> compete(b, ready));
      TurnReceipt firstReceipt = first.get(10, TimeUnit.SECONDS);
      TurnReceipt secondReceipt = second.get(10, TimeUnit.SECONDS);
      assertTrue((firstReceipt == null) ^ (secondReceipt == null));
      var winner = firstReceipt != null ? firstReceipt : secondReceipt;
      assertEquals(
          winner,
          runtime.submitTurn(
              firstReceipt != null ? a : b,
              (session, commands, entries) -> {
                throw new AssertionError("replay must not prepare");
              }));
      assertEquals(1, queued(root.threadId()).size());
      assertEquals(
          "IDEMPOTENCY_KEY_REUSED",
          assertThrows(
                  DomainException.class,
                  () ->
                      runtime.submitTurn(
                          start(
                              root.threadId(),
                              root.rootEntryId(),
                              OTHER_ACTOR,
                              firstReceipt != null ? a.idempotencyKey() : b.idempotencyKey(),
                              firstReceipt != null ? "first" : "second"),
                          AcceptancePreflight.IDENTITY))
              .reason());
    }
  }

  /** Consecutive appends share the frozen execution identity and replay the accepted receipt. */
  @Test
  void persistsFrozenIdentityAcrossConsecutiveAppends() {
    var root = seedThreadBaseline(store);
    var start = start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "opening");
    var opened = runtime.submitTurn(start, AcceptancePreflight.IDENTITY);
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () -> runtime.setTurnYolo(root.threadId(), opened.turnId(), OTHER_ACTOR, true))
            .reason());
    assertTrue(runtime.setTurnYolo(root.threadId(), opened.turnId(), ACTOR, true).yoloEnabled());
    var append =
        new TurnCommand.Append(
            root.threadId(), ACTOR, new UUID(2, 2), opened.turnId(), message("next"));
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            root.threadId(),
                            OTHER_ACTOR,
                            append.idempotencyKey(),
                            opened.turnId(),
                            append.message()),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertEquals(
        "IDEMPOTENCY_KEY_REUSED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            root.threadId(), ACTOR, KEY, opened.turnId(), start.message()),
                        AcceptancePreflight.IDENTITY))
            .reason());
    var appended = runtime.submitTurn(append, AcceptancePreflight.IDENTITY);
    var initialCommand = queued(root.threadId()).getFirst();
    var initial = assertInstanceOf(UserMessageCommandPayload.class, initialCommand.payload());
    assertEquals(
        new TurnIdentity(
            opened.turnId(),
            ACTOR,
            new UUID(0L, 999L),
            start.agent(),
            start.placement(),
            List.of(),
            root.rootEntryId(),
            0L),
        initial.identity());

    assertEquals(
        initial.identity(),
        assertInstanceOf(
                UserMessageCommandPayload.class, queued(root.threadId()).getLast().payload())
            .identity());
    var secondAppend =
        new TurnCommand.Append(
            root.threadId(), ACTOR, new UUID(2, 4), opened.turnId(), message("again"));
    var secondReceipt = runtime.submitTurn(secondAppend, AcceptancePreflight.IDENTITY);
    assertEquals(opened.turnId(), secondReceipt.turnId());
    assertEquals(
        initial.identity(), runtime.findAcceptedAppendAuthorization(secondAppend).orElseThrow());
    assertEquals(secondReceipt, runtime.submitTurn(secondAppend, AcceptancePreflight.IDENTITY));
    assertEquals(ACTOR, runtime.findActiveTurn(root.threadId()).orElseThrow().actorId());
    processOneTurn();
    assertEquals(0, queued(root.threadId()).size());
    var path =
        store.transaction(
            tx ->
                tx.entries()
                    .loadPath(tx.threads().find(root.threadId()).orElseThrow().headEntryId()));
    var persisted =
        path.entries().stream()
            .map(entry -> entry.payload())
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals(initial.identity(), persisted.identity());
    var appendAuthorization = runtime.findAcceptedAppendAuthorization(append).orElseThrow();
    assertEquals(start.spaceId(), appendAuthorization.spaceId());
    assertEquals(initial.identity().authorizationEpoch(), appendAuthorization.authorizationEpoch());
    assertEquals(appended, runtime.submitTurn(append, AcceptancePreflight.IDENTITY));
    assertEquals(
        "TURN_HEAD_CHANGED",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        start(
                            root.threadId(),
                            root.rootEntryId(),
                            ACTOR,
                            new UUID(2, 3),
                            "stale head"),
                        AcceptancePreflight.IDENTITY))
            .reason());

    assertTrue(queued(root.threadId()).isEmpty());
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () -> runtime.setTurnYolo(root.threadId(), opened.turnId(), ACTOR, false))
            .reason());
    var settled = store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow());
    assertTrue(settled.yoloEnabled());
    assertTrue(runtime.findActiveTurn(root.threadId()).isEmpty());
    UUID siblingId = new UUID(3, 3);
    var branchReceipt =
        runtime.createExecutionBranch(
            root.threadId(),
            settled.headEntryId(),
            null,
            siblingId,
            "sibling",
            opening(new UUID(2, 2), "branch opening"),
            AcceptancePreflight.IDENTITY);
    processOneTurn();
    var branch = store.transaction(tx -> tx.threads().find(branchReceipt.threadId()).orElseThrow());
    assertTrue(runtime.findActiveTurn(branch.id()).isEmpty());
    runtime.submitTurn(
        start(root.threadId(), settled.headEntryId(), OTHER_ACTOR, new UUID(2, 3), "handoff"),
        AcceptancePreflight.IDENTITY);
    assertFalse(
        store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow()).yoloEnabled());
    var otherRoot =
        runtime.submitTurn(
            start(branch.id(), branch.headEntryId(), ACTOR, KEY, "independent root"),
            AcceptancePreflight.IDENTITY);
    assertEquals(root.sessionId(), otherRoot.sessionId());
    assertEquals(1, queued(branch.id()).size());
  }

  @Test
  void appliedStartsAndAppendsReplayOnlyExactAcceptedRequests() {
    var root = seedThreadBaseline(store);
    var first = start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "first");
    var firstReceipt = runtime.submitTurn(first, AcceptancePreflight.IDENTITY);
    processOneTurn();
    assertEquals(firstReceipt, runtime.submitTurn(first, AcceptancePreflight.IDENTITY));
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "changed"),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        start(root.threadId(), root.rootEntryId(), OTHER_ACTOR, KEY, "first"),
                        AcceptancePreflight.IDENTITY))
            .reason());

    UUID secondKey = new UUID(2, 2);
    UUID secondHead =
        store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow().headEntryId());
    var second = start(root.threadId(), secondHead, ACTOR, secondKey, "second");
    var secondReceipt = runtime.submitTurn(second, AcceptancePreflight.IDENTITY);
    var append =
        new TurnCommand.Append(
            root.threadId(), ACTOR, new UUID(2, 4), secondReceipt.turnId(), message("append"));
    var appendReceipt = runtime.submitTurn(append, AcceptancePreflight.IDENTITY);
    assertEquals(secondReceipt.turnId(), appendReceipt.turnId());
    processOneTurn();
    assertTrue(queued(root.threadId()).isEmpty());
    assertEquals(secondReceipt, runtime.submitTurn(second, AcceptancePreflight.IDENTITY));
    assertEquals(appendReceipt, runtime.submitTurn(append, AcceptancePreflight.IDENTITY));
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        start(root.threadId(), secondHead, ACTOR, secondKey, "changed"),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        start(root.threadId(), secondHead, OTHER_ACTOR, secondKey, "second"),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            root.threadId(),
                            ACTOR,
                            append.idempotencyKey(),
                            secondReceipt.turnId(),
                            message("changed")),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertEquals(
        HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(),
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            root.threadId(),
                            OTHER_ACTOR,
                            append.idempotencyKey(),
                            secondReceipt.turnId(),
                            append.message()),
                        AcceptancePreflight.IDENTITY))
            .reason());
    assertTrue(
        runtime
            .findAcceptedAppendAuthorization(
                new TurnCommand.Append(
                    root.threadId(), ACTOR, KEY, firstReceipt.turnId(), first.message()))
            .isEmpty());
  }

  @Test
  void acceptedAppendAuthorizationRejectsStartKeyAndChangedRequest() {
    var root = seedThreadBaseline(store);
    var first = start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "first");
    var firstReceipt = runtime.submitTurn(first, AcceptancePreflight.IDENTITY);
    var appendKey = new UUID(2, 5);
    var append =
        new TurnCommand.Append(
            root.threadId(), ACTOR, appendKey, firstReceipt.turnId(), message("append"));
    runtime.submitTurn(append, AcceptancePreflight.IDENTITY);
    processOneTurn();
    assertTrue(
        runtime
            .findAcceptedAppendAuthorization(
                new TurnCommand.Append(
                    root.threadId(), ACTOR, KEY, firstReceipt.turnId(), first.message()))
            .isEmpty());
    assertTrue(
        runtime
            .findAcceptedAppendAuthorization(
                new TurnCommand.Append(
                    root.threadId(), ACTOR, appendKey, firstReceipt.turnId(), message("changed")))
            .isEmpty());
    assertTrue(
        runtime
            .findAcceptedAppendAuthorization(
                new TurnCommand.Append(
                    root.threadId(),
                    OTHER_ACTOR,
                    appendKey,
                    firstReceipt.turnId(),
                    append.message()))
            .isEmpty());
    assertEquals(
        firstReceipt.turnId(),
        runtime.findAcceptedAppendAuthorization(append).orElseThrow().turnId());
  }

  @Test
  void idleEnablerKeepsYoloEvenWhenThePreviousTurnBelongedToSomeoneElse() {
    var root = seedThreadBaseline(store);
    runtime.submitTurn(
        start(root.threadId(), root.rootEntryId(), OTHER_ACTOR, KEY, "first"),
        AcceptancePreflight.IDENTITY);
    processOneTurn();

    var enabled = runtime.setThreadYolo(root.threadId(), ACTOR, true);
    assertEquals(enabled, runtime.setThreadYolo(root.threadId(), OTHER_ACTOR, true));
    runtime.submitTurn(
        start(root.threadId(), enabled.headEntryId(), ACTOR, new UUID(2, 2), "second"),
        AcceptancePreflight.IDENTITY);

    assertEquals(
        ACTOR,
        store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow()).yoloEnabledBy());
  }

  @Test
  void enablingDuringOwnTurnKeepsYoloOnTheNextTurnByTheSameActor() {
    var root = seedThreadBaseline(store);
    var opened =
        runtime.submitTurn(
            start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "first"),
            AcceptancePreflight.IDENTITY);
    runtime.setTurnYolo(root.threadId(), opened.turnId(), ACTOR, true);
    processOneTurn();
    var settled = store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow());

    runtime.submitTurn(
        start(root.threadId(), settled.headEntryId(), ACTOR, new UUID(2, 2), "second"),
        AcceptancePreflight.IDENTITY);

    assertEquals(
        ACTOR,
        store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow()).yoloEnabledBy());
  }

  /**
   * A queued-only Stop replays only for the original Actor/turn and cannot stop the next
   * reservation.
   */
  @Test
  void queuedTurnStopIsScopedEvenAfterTheNextStart() {
    var root = seedThreadBaseline(store);
    var opening =
        runtime.submitTurn(
            start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "first"),
            AcceptancePreflight.IDENTITY);
    long version = runtime.findThreadState(root.threadId()).orElseThrow().version();
    var stop =
        new TurnStopCommand(root.threadId(), ACTOR, opening.turnId(), new UUID(8, 1), version);
    assertFalse(runtime.stopTurn(stop).replayed());
    var head =
        store.transaction(tx -> tx.threads().find(root.threadId()).orElseThrow().headEntryId());
    var next =
        runtime.submitTurn(
            start(root.threadId(), head, OTHER_ACTOR, new UUID(2, 2), "next"),
            AcceptancePreflight.IDENTITY);
    assertTrue(runtime.stopTurn(stop).replayed());
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.stopTurn(
                        new TurnStopCommand(
                            root.threadId(),
                            OTHER_ACTOR,
                            next.turnId(),
                            stop.stopRequestId(),
                            version)))
            .reason());
    assertEquals(next.turnId(), runtime.findActiveTurn(root.threadId()).orElseThrow().turnId());
  }

  @Test
  void waitingOwnerAppendStartsAnotherInputWhileChildRemainsLive() {
    var root = seedThreadBaseline(store);
    var receipt =
        runtime.submitTurn(
            start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "opening"),
            AcceptancePreflight.IDENTITY);
    processOneTurn();
    UUID child = spawnWaitingChild(root.threadId());
    assertEquals(
        ThreadRuntimeStatus.WAITING, runtime.getThreadSnapshot(root.threadId()).runtimeStatus());
    assertEquals(
        "TURN_TARGET_INACTIVE",
        assertThrows(
                DomainException.class,
                () ->
                    runtime.submitTurn(
                        new TurnCommand.Append(
                            root.threadId(),
                            OTHER_ACTOR,
                            UUID.randomUUID(),
                            receipt.turnId(),
                            message("intrude")),
                        AcceptancePreflight.IDENTITY))
            .reason());
    var before = runtime.findThreadState(root.threadId()).orElseThrow();
    runtime.submitTurn(
        new TurnCommand.Append(
            root.threadId(), ACTOR, UUID.randomUUID(), receipt.turnId(), message("append")),
        AcceptancePreflight.IDENTITY);
    processOneTurn();
    var snapshot = runtime.getThreadSnapshot(root.threadId());
    assertFalse(before.headEntryId().equals(snapshot.thread().headEntryId()));
    var starts =
        snapshot.entrySlice().entries().stream()
            .map(entry -> entry.payload())
            .filter(TurnStartPayload.class::isInstance)
            .map(TurnStartPayload.class::cast)
            .toList();
    assertEquals(2, starts.size());
    assertEquals(starts.getFirst().identity(), starts.getLast().identity());
    assertEquals(ThreadRuntimeStatus.WAITING, snapshot.runtimeStatus());
    assertEquals(
        ThreadExecutionControl.RUNNABLE,
        runtime.findThreadState(child).orElseThrow().executionControl());
    assertEquals(
        1, store.<Integer>transaction(tx -> tx.joins().countIncompleteChildren(root.threadId())));
  }

  @Test
  void waitingOwnerCanStopTheWholeTree() {
    var root = seedThreadBaseline(store);
    var receipt =
        runtime.submitTurn(
            start(root.threadId(), root.rootEntryId(), ACTOR, KEY, "opening"),
            AcceptancePreflight.IDENTITY);
    processOneTurn();
    UUID child = spawnWaitingChild(root.threadId());
    var before = runtime.findThreadState(root.threadId()).orElseThrow();
    runtime.stopTurn(
        new TurnStopCommand(
            root.threadId(), ACTOR, receipt.turnId(), UUID.randomUUID(), before.version()));
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(root.threadId()).orElseThrow().executionControl());
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(child).orElseThrow().executionControl());
  }

  private UUID spawnWaitingChild(UUID parent) {
    UUID child = UUID.randomUUID();
    var current = runtime.findThreadState(parent).orElseThrow();
    runtime.spawn(
        new SpawnRequest(
            child,
            UUID.randomUUID(),
            branchSettings(),
            List.of(
                new NewThreadCommand(
                    new UserMessageCommandPayload(message("child")),
                    UUID.randomUUID(),
                    "a".repeat(64))),
            parent,
            current.headEntryId(),
            null,
            false,
            ThreadConstraints.NONE,
            ThreadKind.SUBAGENT,
            JoinDelivery.NOTIFY_PARENT,
            SpawnRequest.Budget.unlimited(),
            UUID.randomUUID(),
            "b".repeat(64),
            "Agent execution",
            null),
        AcceptancePreflight.IDENTITY);
    // 持有子 Work 的租约但不运行它；随后唤醒的父 Work 可以确定性地立即执行。
    var held =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, new UUID(5, 2), Duration.ofMinutes(5), null))
            .orElseThrow();
    assertEquals(child, held.target().id());
    return child;
  }

  private void processOneTurn() {
    var registry =
        builtinRegistry(
            store,
            (threadId, sessionId, path, prep, preparationJson) ->
                new TurnResolver.Rejected(
                    new AssistantError("TEST_REJECTION", "test terminal outcome")));
    var processor =
        new ThreadProcessor(
            store,
            registry,
            new ThreadProcessorConfig(
                () -> Duration.ofSeconds(5), () -> new CompactionConfig(20_000)));
    var claim =
        store
            .transaction(
                tx ->
                    tx.work()
                        .claimNext(
                            WorkTargetType.THREAD, new UUID(5, 1), Duration.ofSeconds(30), null))
            .orElseThrow();
    processor.process(claim);
  }

  private List<ThreadCommand> queued(UUID threadId) {
    return store.transaction(tx -> tx.commands().listQueued(threadId));
  }

  private TurnReceipt compete(TurnCommand.Start command, CyclicBarrier ready) throws Exception {
    ready.await(10, TimeUnit.SECONDS);
    try {
      return runtime.submitTurn(command, AcceptancePreflight.IDENTITY);
    } catch (DomainException conflict) {
      assertEquals("TURN_BUSY", conflict.reason());
      return null;
    }
  }

  private static TurnCommand.Start start(
      UUID threadId, UUID head, UUID actor, UUID key, String text) {
    var agent = new TurnIdentity.AgentRef(branchSettings().agentId(), ACTOR, "builtin");
    return new TurnCommand.Start(
        threadId,
        actor,
        key,
        head,
        agent.agentId(),
        null,
        message(text),
        agent,
        new TurnIdentity.Placement(new UUID(4, 2), new UUID(0L, 998L), "/test"),
        new UUID(0L, 999L));
  }

  private static OpeningTurn opening(UUID key, String text) {
    var agent = new TurnIdentity.AgentRef(branchSettings().agentId(), ACTOR, "builtin");
    return new OpeningTurn(
        ACTOR,
        key,
        null,
        message(text),
        agent,
        new TurnIdentity.Placement(new UUID(4, 2), new UUID(0L, 998L), "/test"),
        new UUID(0L, 999L));
  }

  private static AgentMessage message(String text) {
    return new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
  }

  private void assertReplayConflict(AcceptCommandsCommand command, AcceptancePreflight preflight) {
    var conflict =
        assertThrows(DomainException.class, () -> runtime.acceptCommands(command, preflight));
    assertEquals(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(), conflict.reason());
  }

  private static AcceptCommandsCommand submit(
      AcceptCommandsTarget.Thread target, String text, UUID actor) {
    var message = new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(text)));
    return new AcceptCommandsCommand(
        target,
        List.of(
            new NewThreadCommand(
                new UserMessageCommandPayload(message),
                KEY,
                ThreadCommandPayloadJsonCodec.requestHash(new UserMessageCommandPayload(message)))),
        actor);
  }
}
