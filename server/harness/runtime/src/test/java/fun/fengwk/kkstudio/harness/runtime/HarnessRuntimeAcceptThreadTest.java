package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedThreadAt;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.submitUserTurn;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.turnStart;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.loadCommandsByThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.TurnCommand;
import fun.fengwk.kkstudio.harness.api.TurnReceipt;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadConstraints;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;
import fun.fengwk.kkstudio.harness.spi.work.WorkTarget;
import fun.fengwk.kkstudio.harness.spi.work.WorkTargetType;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 用户回合入口的原子写入、重放、附件物化与 preflight 回滚。 */
class HarnessRuntimeAcceptThreadTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  private static void assertConflict(HarnessConflictReason reason, DomainException error) {
    assertEquals(DomainErrorCode.CONFLICT, error.code());
    assertEquals(reason.name(), error.reason());
  }

  @Test
  void acceptsUserTurnWithSequenceAndThreadWork() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    TurnReceipt receipt =
        submitUserTurn(
            runtime, baseline.threadId(), baseline.rootEntryId(), TestIds.id(1), "hello");

    assertEquals(baseline.sessionId(), receipt.sessionId());
    assertEquals(baseline.threadId(), receipt.threadId());
    assertEquals(1L, receipt.commandSequence());

    ThreadState thread =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    assertEquals(2L, thread.nextCommandSequence());
    assertEquals(1L, thread.version());
    assertEquals(ThreadExecutionControl.RUNNABLE, thread.executionControl());
    List<ThreadCommand> commands =
        store.transaction(tx -> loadCommandsByThread(tx, baseline.threadId()));
    assertEquals(1, commands.size());
    assertEquals(1L, commands.getFirst().sequence());
    boolean workRequested =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .isPresent());
    assertTrue(workRequested);
  }

  @Test
  void materializedPreflightReplayMatchesOriginalRequest() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UserMessageCommandPayload rawPayload =
        new UserMessageCommandPayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new AttachmentMessageContent(TestIds.id(77), null),
                    new TextMessageContent("please summarize"))));
    TurnCommand.Start turn =
        new TurnCommand.Start(
            baseline.threadId(),
            TestIds.id(5),
            TestIds.id(1),
            baseline.rootEntryId(),
            HarnessRuntimeTestSupport.AGENT_ID,
            null,
            rawPayload.message(),
            new TurnIdentity.AgentRef(HarnessRuntimeTestSupport.AGENT_ID, TestIds.id(5), "fake"),
            new TurnIdentity.Placement(TestIds.id(6), TestIds.id(5), "/"),
            TestIds.id(7));
    AcceptancePreflight materialize =
        (session, input) -> {
          UserMessageCommandPayload user = (UserMessageCommandPayload) input;
          return new UserMessageCommandPayload(
              new AgentMessage(
                  AgentMessageRole.USER,
                  List.of(
                      ResourceMessageContent.media(TestIds.id(88), "photo.png"),
                      new TextMessageContent("please summarize"))),
              user.identity(),
              user.appendToTurnId(),
              user.settings(),
              user.preparationJson());
        };

    TurnReceipt first = runtime.submitTurn(turn, materialize);
    List<ThreadCommand> stored =
        store.transaction(tx -> loadCommandsByThread(tx, baseline.threadId()));
    assertEquals(1, stored.size());
    assertEquals(first.commandSequence(), stored.getFirst().sequence());
    assertEquals(TurnAdmission.requestDigest(turn, rawPayload), stored.getFirst().requestHash());
    assertTrue(
        stored.getFirst().payload() instanceof UserMessageCommandPayload persisted
            && persisted.message().contents().stream()
                .anyMatch(content -> content instanceof ResourceMessageContent));

    TurnReceipt replay =
        runtime.submitTurn(
            turn,
            (session, input) -> {
              throw new AssertionError("replay must not run preflight");
            });
    assertEquals(first, replay);
    assertEquals(
        1, store.<Integer>transaction(tx -> loadCommandsByThread(tx, baseline.threadId()).size()));
    assertEquals(1L, runtime.findThreadState(baseline.threadId()).orElseThrow().version());
  }

  @Test
  void preflightFailureRollsBackTurnAcceptance() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    TurnCommand.Start turn =
        turnStart(
            baseline.threadId(), baseline.rootEntryId(), TestIds.id(5), TestIds.id(1), "hello");

    assertThrows(
        IllegalStateException.class,
        () ->
            runtime.submitTurn(
                turn,
                (session, input) -> {
                  throw new IllegalStateException("materialization failed");
                }));

    boolean noCommands =
        store.transaction(tx -> loadCommandsByThread(tx, baseline.threadId()).isEmpty());
    assertTrue(noCommands);
    ThreadState thread = runtime.findThreadState(baseline.threadId()).orElseThrow();
    assertEquals(0L, thread.version());
    assertEquals(1L, thread.nextCommandSequence());
    boolean noWork =
        store.transaction(
            tx ->
                tx.work()
                    .find(new WorkTarget(WorkTargetType.THREAD, baseline.threadId()))
                    .isEmpty());
    assertTrue(noWork);
  }

  @Test
  void sameTurnKeyReplaysAndConflictsForDifferentRequestOrActor() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID key = TestIds.id(1);
    UUID actor = TestIds.id(5);
    TurnReceipt first =
        submitUserTurn(runtime, baseline.threadId(), baseline.rootEntryId(), actor, key, "raw");

    TurnReceipt replay =
        submitUserTurn(runtime, baseline.threadId(), baseline.rootEntryId(), actor, key, "raw");
    assertEquals(first, replay);

    DomainException changed =
        assertThrows(
            DomainException.class,
            () ->
                submitUserTurn(
                    runtime, baseline.threadId(), baseline.rootEntryId(), actor, key, "changed"));
    assertConflict(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, changed);

    DomainException otherActor =
        assertThrows(
            DomainException.class,
            () ->
                submitUserTurn(
                    runtime,
                    baseline.threadId(),
                    baseline.rootEntryId(),
                    TestIds.id(8),
                    key,
                    "raw"));
    assertConflict(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, otherActor);
    assertEquals(1L, runtime.findThreadState(baseline.threadId()).orElseThrow().version());
  }

  @Test
  void siblingThreadsInSameSessionDoNotSerializeEachOther() throws Exception {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID sibling = seedThreadAt(store, baseline.rootEntryId());
    CyclicBarrier barrier = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var first =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return submitUserTurn(
                    runtime, baseline.threadId(), baseline.rootEntryId(), TestIds.id(1), "a");
              });
      var second =
          pool.submit(
              () -> {
                barrier.await(10, TimeUnit.SECONDS);
                return submitUserTurn(runtime, sibling, baseline.rootEntryId(), TestIds.id(2), "b");
              });
      assertEquals(1L, first.get(10, TimeUnit.SECONDS).commandSequence());
      assertEquals(1L, second.get(10, TimeUnit.SECONDS).commandSequence());
    }
    assertEquals(
        List.of(baseline.threadId(), sibling),
        store.transaction(
            tx -> {
              tx.sessions().lockForKeyShare(baseline.sessionId());
              return tx.threads().listBySession(baseline.sessionId()).stream()
                  .map(ThreadState::id)
                  .toList();
            }));
  }

  @Test
  void turnStartRejectsMissingNonRootAndStaleHead() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    DomainException missing =
        assertThrows(
            DomainException.class,
            () ->
                submitUserTurn(
                    runtime, TestIds.id(9001), baseline.rootEntryId(), TestIds.id(5), "x"));
    assertEquals(DomainErrorCode.NOT_FOUND, missing.code());

    UUID childId = UUID.randomUUID();
    store.transaction(
        tx -> {
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      baseline.sessionId(),
                      baseline.threadId(),
                      baseline.rootEntryId(),
                      "a".repeat(64),
                      "child",
                      baseline.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      ThreadConstraints.NONE,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      1L,
                      0L,
                      T0,
                      T0));
          return null;
        });
    DomainException nonRoot =
        assertThrows(
            DomainException.class,
            () -> submitUserTurn(runtime, childId, baseline.rootEntryId(), TestIds.id(5), "x"));
    assertEquals(DomainErrorCode.VALIDATION, nonRoot.code());

    DomainException stale =
        assertThrows(
            DomainException.class,
            () ->
                submitUserTurn(runtime, baseline.threadId(), TestIds.id(9002), TestIds.id(5), "x"));
    assertConflict(HarnessConflictReason.TURN_HEAD_CHANGED, stale);
  }

  @Test
  void startRejectsBusyRootAndAppendValidatesActiveTurn() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    UUID actor = TestIds.id(5);
    TurnReceipt opened =
        submitUserTurn(
            runtime, baseline.threadId(), baseline.rootEntryId(), actor, TestIds.id(1), "open");
    TurnIdentity active = runtime.findActiveTurn(baseline.threadId()).orElseThrow();

    DomainException busy =
        assertThrows(
            DomainException.class,
            () ->
                submitUserTurn(
                    runtime,
                    baseline.threadId(),
                    baseline.rootEntryId(),
                    actor,
                    TestIds.id(2),
                    "second"));
    assertConflict(HarnessConflictReason.TURN_BUSY, busy);

    DomainException wrongTurn =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurn(
                    new TurnCommand.Append(
                        baseline.threadId(),
                        actor,
                        TestIds.id(3),
                        TestIds.id(9999),
                        AgentMessage.user("append")),
                    AcceptancePreflight.IDENTITY));
    assertConflict(HarnessConflictReason.TURN_TARGET_INACTIVE, wrongTurn);

    TurnCommand.Append valid =
        new TurnCommand.Append(
            baseline.threadId(),
            actor,
            TestIds.id(4),
            active.turnId(),
            AgentMessage.user("append"));
    TurnReceipt appendReceipt = runtime.submitTurn(valid, AcceptancePreflight.IDENTITY);
    assertEquals(opened.turnId(), appendReceipt.turnId());
    assertEquals(2L, appendReceipt.commandSequence());
    assertEquals(
        active.turnId(), runtime.findAcceptedAppendAuthorization(valid).orElseThrow().turnId());
    assertTrue(
        runtime
            .findAcceptedAppendAuthorization(
                new TurnCommand.Append(
                    baseline.threadId(),
                    actor,
                    TestIds.id(4),
                    TestIds.id(9998),
                    AgentMessage.user("append")))
            .isEmpty());

    runtime.rejectAppendKeyReuse(valid);
    DomainException reused =
        assertThrows(
            DomainException.class,
            () ->
                runtime.rejectAppendKeyReuse(
                    new TurnCommand.Append(
                        baseline.threadId(),
                        actor,
                        TestIds.id(4),
                        active.turnId(),
                        AgentMessage.user("other"))));
    assertConflict(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, reused);
  }

  @Test
  void freezeStartValidatesModelOverrideDriver() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    TurnCommand.Start base =
        turnStart(
            baseline.threadId(), baseline.rootEntryId(), TestIds.id(5), TestIds.id(1), "start");
    runtime.submitTurn(
        new TurnCommand.Start(
            base.threadId(),
            base.actorId(),
            base.idempotencyKey(),
            base.expectedHeadEntryId(),
            base.agentId(),
            new ExecutionSelection(base.agent().driverId(), "{}"),
            base.message(),
            base.agent(),
            base.placement(),
            base.spaceId()),
        AcceptancePreflight.IDENTITY);

    HarnessRuntimeTestSupport.Baseline baseline2 = seedBaseline(store);
    TurnCommand.Start base2 =
        turnStart(
            baseline2.threadId(), baseline2.rootEntryId(), TestIds.id(5), TestIds.id(2), "other");
    String otherDriver = base.agent().driverId().equals("fake") ? "builtin" : "fake";
    DomainException mismatch =
        assertThrows(
            DomainException.class,
            () ->
                runtime.submitTurn(
                    new TurnCommand.Start(
                        base2.threadId(),
                        base2.actorId(),
                        base2.idempotencyKey(),
                        base2.expectedHeadEntryId(),
                        base2.agentId(),
                        new ExecutionSelection(otherDriver, "{}"),
                        base2.message(),
                        base2.agent(),
                        base2.placement(),
                        base2.spaceId()),
                    AcceptancePreflight.IDENTITY));
    assertEquals("model override does not match Agent driver", mismatch.getMessage());
  }

  @Test
  void preflightReturningNonUserMessageRollsBack() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    assertThrows(
        IllegalStateException.class,
        () ->
            runtime.submitTurn(
                turnStart(
                    baseline.threadId(),
                    baseline.rootEntryId(),
                    TestIds.id(5),
                    TestIds.id(1),
                    "hello"),
                (session, input) -> new CustomMessageCommandPayload(AgentMessage.user("wrong"))));
    boolean noCommands =
        store.transaction(tx -> loadCommandsByThread(tx, baseline.threadId()).isEmpty());
    assertTrue(noCommands);
  }

  @Test
  void receiptWithoutTurnIdentityConflictsAndRevocationReadsStoppedIdentity() {
    HarnessRuntimeTestSupport.Baseline baseline = seedBaseline(store);
    TurnCommand.Start turn =
        turnStart(
            baseline.threadId(), baseline.rootEntryId(), TestIds.id(5), TestIds.id(1), "hello");
    String digest =
        TurnAdmission.requestDigest(turn, new UserMessageCommandPayload(turn.message()));
    store.transaction(
        tx -> {
          tx.threads().lock(baseline.threadId());
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          baseline.threadId(),
                          1L,
                          new CustomMessageCommandPayload(AgentMessage.user("seed")),
                          turn.idempotencyKey(),
                          digest,
                          null,
                          null,
                          null,
                          T0,
                          turn.actorId())));
          return null;
        });
    DomainException conflict =
        assertThrows(
            DomainException.class, () -> runtime.submitTurn(turn, AcceptancePreflight.IDENTITY));
    assertConflict(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED, conflict);

    runtime.stopRevokedTurns(List.of(baseline.threadId()), identity -> false, (id, fact) -> false);
    runtime.stopRoot(baseline.threadId());
    runtime.stopRevokedTurns(List.of(baseline.threadId()), identity -> false, (id, fact) -> false);
    assertEquals(
        ThreadExecutionControl.STOPPED,
        runtime.findThreadState(baseline.threadId()).orElseThrow().executionControl());
  }
}
