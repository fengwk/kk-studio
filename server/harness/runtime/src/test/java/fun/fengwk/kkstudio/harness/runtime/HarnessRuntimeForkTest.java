package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.OpeningTurn;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class HarnessRuntimeForkTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  @Test
  void idleSessionForkCopiesHistoryWithoutAcceptingCommands() {
    HarnessRuntimeTestSupport.ContinuationBaseline baseline =
        HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    // Fork copies history, not an enabled execution permission from the source.
    store.transaction(
        tx -> {
          ThreadState source = tx.threads().lock(baseline.threadId()).orElseThrow();
          tx.threads().update(source.setRootYolo(TestIds.id(700), T0));
          return null;
        });
    var fork =
        runtime.createForkedSession(
            TestIds.id(901),
            TestIds.id(902),
            "fork",
            baseline.threadId(),
            baseline.turnEndEntryId(),
            ignored -> {},
            (sessionId, entries) -> {});

    assertFalse(fork.yoloEnabled());
    assertEquals(TestIds.id(901), fork.sessionId());
    assertEquals(1L, fork.nextCommandSequence());
    EntryPath path = store.transaction(tx -> tx.entries().loadPath(fork.headEntryId()));
    assertEquals(5, path.entries().size());
    assertEquals(TestIds.id(901), path.head().sessionId());

    // 重放不能再次复制历史或保留资源。
    assertEquals(
        fork,
        runtime.createForkedSession(
            fork.sessionId(),
            fork.id(),
            "fork",
            baseline.threadId(),
            baseline.turnEndEntryId(),
            ignored -> {},
            (sessionId, entries) -> {
              throw new AssertionError("replay must not retain resources twice");
            }));
  }

  @Test
  void forkCannotReuseItsSourceThreadIdAsTheTarget() {
    var source = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    UUID targetSessionId = TestIds.id(901);

    var conflict =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createForkedSession(
                    targetSessionId,
                    source.threadId(),
                    "fork",
                    source.threadId(),
                    source.turnEndEntryId(),
                    ignored -> {
                      throw new AssertionError("conflict must not insert placement");
                    },
                    (session, entries) -> {
                      throw new AssertionError("conflict must not retain resources");
                    }));

    assertEquals(HarnessConflictReason.THREAD_ID_REUSED.name(), conflict.reason());
    assertEquals(source.sessionId(), runtime.findThreadSessionId(source.threadId()).orElseThrow());
  }

  @Test
  void forkCopiesNeitherPrivateSystemNorTheOriginalExecutionIdentity() {
    // Inspect the new raw ledger, not just its public DTO, so copying cannot hide a retained grant.
    var source =
        store.transaction(
            tx -> {
              var sessionId = tx.nextId();
              var threadId = tx.nextId();
              var root = HarnessRuntimeTestSupport.rootEntry(tx.nextId(), sessionId);
              var system =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      root.id(),
                      new SystemPayload(
                          Map.of("agent", "private owner instruction"), List.of(), List.of(), true),
                      T0);
              var settings = HarnessRuntimeTestSupport.settings();
              var identity =
                  new TurnIdentity(
                      tx.nextId(),
                      tx.nextId(),
                      new TurnIdentity.AgentSnapshot(
                          tx.nextId(),
                          tx.nextId(),
                          "v1",
                          settings.execution().driver(),
                          settings,
                          "{}"),
                      null,
                      "source-grant",
                      root.id(),
                      0);
              var start =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      system.id(),
                      new TurnStartPayload(
                          TurnStartReason.INPUT,
                          settings,
                          threadId,
                          null,
                          null,
                          null,
                          null,
                          null,
                          identity),
                      T0);
              var input =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      start.id(),
                      new MessagePayload(
                          AgentMessage.user("shared question"),
                          null,
                          null,
                          "<system-reminder>\nYou are working in a shared ChatSpace. private injection\n</system-reminder>",
                          List.of()),
                      T0);
              var assistant = HarnessRuntimeTestSupport.assistantPayload();
              var output =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      input.id(),
                      new MessagePayload(
                          assistant.message(),
                          assistant.assistantMetadata(),
                          null,
                          null,
                          List.of(
                              new NativeToolCall(
                                  "Read",
                                  "private input",
                                  "private output",
                                  "completed",
                                  null,
                                  List.of("private path")))),
                      T0);
              var end =
                  HarnessRuntimeTestSupport.turnEndEntry(
                      tx.nextId(), sessionId, output.id(), T0, start.id(), false);
              tx.sessions().insert(HarnessRuntimeTestSupport.session(sessionId));
              List.of(root, system, start, input, output, end).forEach(tx.entries()::insert);
              var thread = HarnessRuntimeTestSupport.thread(threadId, sessionId, end.id(), true);
              tx.threads().insert(thread);
              return thread;
            });
    var fork =
        runtime.createForkedSession(
            TestIds.id(980),
            TestIds.id(981),
            "copy",
            source.id(),
            source.headEntryId(),
            ignored -> {},
            (session, entries) -> {});
    var copied = runtime.getThreadHistory(fork.id()).path();
    assertFalse(fork.yoloEnabled());
    assertTrue(copied.systemContext().isEmpty());
    var historicalStart = (TurnStartPayload) copied.entries().get(1).payload();
    assertNull(historicalStart.identity());
    var input = (MessagePayload) copied.entries().get(2).payload();
    assertEquals(AgentMessage.user("shared question"), input.message());
    assertNull(input.injectedContext());
    assertTrue(input.localHistory().sharedContextInjected());
    var output = (MessagePayload) copied.entries().get(3).payload();
    assertTrue(output.nativeToolCalls().isEmpty());
    assertEquals(1, output.localHistory().nativeToolCallCount());
    assertEquals(1, output.localHistory().nativeTools().getFirst().fileChangeCount());
    assertFalse(VisibleHistory.ownsOpenTurnConfiguration(copied, TestIds.id(1)));
  }

  @Test
  void forkCopiesLatestCompleteCompactionAndRemapsItsCutAndTurnIdentity() {
    var sourceSession = TestIds.id(990);
    var sourceThread = TestIds.id(991);
    var settings = HarnessRuntimeTestSupport.settings();
    var root = new Entry(TestIds.id(992), sourceSession, null, new RootPayload(settings), T0);
    var turn =
        new Entry(
            TestIds.id(993),
            sourceSession,
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, sourceThread),
            T0);
    var input =
        new Entry(
            TestIds.id(994),
            sourceSession,
            turn.id(),
            new MessagePayload(AgentMessage.user("before compression"), null, null),
            T0);
    var answer =
        new Entry(
            TestIds.id(995),
            sourceSession,
            input.id(),
            HarnessRuntimeTestSupport.assistantEntry(TestIds.id(996), sourceSession, input.id(), T0)
                .payload(),
            T0);
    var end =
        new Entry(
            TestIds.id(997),
            sourceSession,
            answer.id(),
            HarnessRuntimeTestSupport.turnEndEntry(
                    TestIds.id(998), sourceSession, answer.id(), T0, turn.id(), false)
                .payload(),
            T0);
    var compressionStart =
        new Entry(
            TestIds.id(999),
            sourceSession,
            end.id(),
            new TurnStartPayload(
                TurnStartReason.COMPACTION,
                settings,
                sourceThread,
                100_000,
                16_384,
                CompactionStart.pending(CompactionTrigger.MANUAL, answer.id()),
                null),
            T0);
    var summary =
        new Entry(
            TestIds.id(1000),
            sourceSession,
            compressionStart.id(),
            new CompactionPayload("summary", null),
            T0);
    var compressionEnd =
        new Entry(
            TestIds.id(1001),
            sourceSession,
            summary.id(),
            HarnessRuntimeTestSupport.turnEndEntry(
                    TestIds.id(1002), sourceSession, summary.id(), T0, compressionStart.id(), true)
                .payload(),
            T0);
    var path =
        new EntryPath(
            List.of(root, turn, input, answer, end, compressionStart, summary, compressionEnd));

    var copied =
        store.transaction(
            tx -> {
              var targetSession = TestIds.id(1003);
              tx.sessions().insert(HarnessRuntimeTestSupport.session(targetSession));
              var targetRoot = HarnessRuntimeTestSupport.rootEntry(tx.nextId(), targetSession);
              tx.entries().insert(targetRoot);
              return SessionForkCopy.copyEffectiveContext(
                  tx, targetSession, targetRoot.id(), path, T0);
            });

    assertEquals(7, copied.size());
    var copiedStart = (TurnStartPayload) copied.get(0).payload();
    var copiedCompaction = (TurnStartPayload) copied.get(4).payload();
    assertNull(copiedStart.identity());
    assertEquals(copied.get(2).id(), copiedCompaction.compaction().cutEntryId());
    TurnEndPayload copiedEnd = (TurnEndPayload) copied.getLast().payload();
    assertEquals(copied.get(4).id(), copiedEnd.turnStartEntryId());
    CompactionPayload copiedSummary =
        copied.stream()
            .map(Entry::payload)
            .filter(CompactionPayload.class::isInstance)
            .map(CompactionPayload.class::cast)
            .findFirst()
            .orElseThrow();
    assertEquals("summary", copiedSummary.summaryText());
    assertTrue(
        copied.stream()
            .allMatch(
                entry -> !path.entries().stream().anyMatch(old -> old.id().equals(entry.id()))));
  }

  @Test
  void forkSkipsNativeCompactionRoundAsAGroup() {
    var sourceSession = TestIds.id(1100);
    var sourceThread = TestIds.id(1101);
    var settings = HarnessRuntimeTestSupport.settings();
    var root = new Entry(TestIds.id(1102), sourceSession, null, new RootPayload(settings), T0);
    var inputStart =
        new Entry(
            TestIds.id(1103),
            sourceSession,
            root.id(),
            new TurnStartPayload(TurnStartReason.INPUT, settings, sourceThread),
            T0);
    var user =
        new Entry(
            TestIds.id(1104),
            sourceSession,
            inputStart.id(),
            new MessagePayload(AgentMessage.user("keep this history"), null, null),
            T0);
    var assistant =
        new Entry(
            TestIds.id(1105),
            sourceSession,
            user.id(),
            HarnessRuntimeTestSupport.assistantEntry(TestIds.id(1106), sourceSession, user.id(), T0)
                .payload(),
            T0);
    var inputEnd =
        new Entry(
            TestIds.id(1107),
            sourceSession,
            assistant.id(),
            HarnessRuntimeTestSupport.turnEndEntry(
                    TestIds.id(1108), sourceSession, assistant.id(), T0, inputStart.id(), false)
                .payload(),
            T0);
    var nativeStart =
        new Entry(
            TestIds.id(1109),
            sourceSession,
            inputEnd.id(),
            new TurnStartPayload(
                TurnStartReason.COMPACTION,
                settings,
                sourceThread,
                null,
                null,
                CompactionStart.nativeRequest(),
                null),
            T0);
    var nativeAudit =
        new Entry(
            TestIds.id(1110),
            sourceSession,
            nativeStart.id(),
            new NativeCompactionPayload("manual", 100L, 50L, 50L, 10L, "head", "anchor", "tail"),
            T0);
    var nativeEnd =
        new Entry(
            TestIds.id(1111),
            sourceSession,
            nativeAudit.id(),
            HarnessRuntimeTestSupport.turnEndEntry(
                    TestIds.id(1112), sourceSession, nativeAudit.id(), T0, nativeStart.id(), false)
                .payload(),
            T0);
    var path =
        new EntryPath(
            List.of(
                root, inputStart, user, assistant, inputEnd, nativeStart, nativeAudit, nativeEnd));

    var copied =
        store.transaction(
            tx -> {
              var targetSession = TestIds.id(1113);
              tx.sessions().insert(HarnessRuntimeTestSupport.session(targetSession));
              var targetRoot = HarnessRuntimeTestSupport.rootEntry(tx.nextId(), targetSession);
              tx.entries().insert(targetRoot);
              return SessionForkCopy.copyEffectiveContext(
                  tx, targetSession, targetRoot.id(), path, T0);
            });

    assertEquals(4, copied.size());
    assertTrue(
        copied.stream().noneMatch(entry -> entry.payload() instanceof NativeCompactionPayload));
    assertTrue(
        copied.stream()
            .filter(entry -> entry.payload() instanceof TurnStartPayload)
            .map(entry -> (TurnStartPayload) entry.payload())
            .noneMatch(start -> start.reason() == TurnStartReason.COMPACTION));
    assertFalse(
        copied.stream()
            .anyMatch(
                entry -> entry.payload() instanceof TurnEndPayload end && end.continueModel()));
  }

  @Test
  void branchCutValidationRequiresATurnEndOnTheSourcePath() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    store.transaction(
        tx -> {
          ThreadCreations.validateBranchCut(tx, baseline.threadId(), baseline.turnEndEntryId());
          return null;
        });
    var error =
        assertThrows(
            DomainException.class,
            () ->
                store.transaction(
                    tx -> {
                      ThreadCreations.validateBranchCut(
                          tx, baseline.threadId(), baseline.rootEntryId());
                      return null;
                    }));
    assertEquals(HarnessConflictReason.INVALID_TURN_END.name(), error.reason());
  }

  @Test
  void executionBranchRejectsChangedCreationAndDuplicateName() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    UUID branchId = TestIds.id(900);
    OpeningTurn firstTurn = HarnessRuntimeTestSupport.branchOpeningTurn(branchId);
    HarnessRuntimeTestSupport.createBranch(
        runtime, baseline.threadId(), baseline.turnEndEntryId(), branchId, "branch", firstTurn);
    var changedCreation =
        assertThrows(
            DomainException.class,
            () ->
                HarnessRuntimeTestSupport.createBranch(
                    runtime,
                    baseline.threadId(),
                    baseline.turnEndEntryId(),
                    branchId,
                    "different",
                    firstTurn));
    assertEquals(HarnessConflictReason.IDEMPOTENCY_KEY_REUSED.name(), changedCreation.reason());
    var duplicateName =
        assertThrows(
            DomainException.class,
            () ->
                HarnessRuntimeTestSupport.createBranch(
                    runtime,
                    baseline.threadId(),
                    baseline.turnEndEntryId(),
                    TestIds.id(901),
                    "branch"));
    assertEquals(HarnessConflictReason.THREAD_NAME_CONFLICT.name(), duplicateName.reason());
  }
}
