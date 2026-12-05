package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessageCommand;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsCommand;
import fun.fengwk.kkstudio.harness.api.AcceptCommandsTarget;
import fun.fengwk.kkstudio.harness.api.AcceptedCommands;
import fun.fengwk.kkstudio.harness.api.HarnessConflictReason;
import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.thread.SetThreadYoloCommand;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.spi.AcceptancePreflight;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

class HarnessRuntimeForkTest {

  private InMemoryHarnessStore store;
  private HarnessRuntime runtime;

  @BeforeEach
  void setUp() {
    store = new InMemoryHarnessStore();
    runtime = HarnessRuntimeTestSupport.runtime(store, Clock.fixed(T0, ZoneOffset.UTC));
  }

  @Test
  void idleBranchCanAcceptCommandsOnItsExistingThread() {
    HarnessRuntimeTestSupport.ContinuationBaseline baseline =
        HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    var branch =
        runtime.createIdleBranch(
            baseline.threadId(), baseline.turnEndEntryId(), TestIds.id(900), "branch");

    AcceptedCommands accepted =
        runtime.acceptCommands(
            new AcceptCommandsCommand(
                new AcceptCommandsTarget.Thread(branch.id()),
                List.of(userMessageCommand(TestIds.id(1), "hello"))),
            AcceptancePreflight.IDENTITY);

    assertEquals(branch.id(), accepted.thread().id());
    assertEquals(baseline.sessionId(), accepted.session().id());
    EntryPath path =
        store.transaction(tx -> tx.entries().loadPath(accepted.thread().headEntryId()));
    assertEquals(baseline.turnEndEntryId(), path.head().id());

    // 创建请求重放返回当前 Thread，不重置已接受命令的序号。
    assertEquals(
        accepted.thread(),
        runtime.createIdleBranch(
            baseline.threadId(), baseline.turnEndEntryId(), branch.id(), "branch"));
  }

  @Test
  void idleSessionForkCopiesHistoryWithoutAcceptingCommands() {
    HarnessRuntimeTestSupport.ContinuationBaseline baseline =
        HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    // Fork copies history, not an enabled execution permission from the source.
    runtime.setThreadYolo(new SetThreadYoloCommand(baseline.threadId(), true));
    var fork =
        runtime.createIdleFork(
            baseline.threadId(),
            baseline.turnEndEntryId(),
            TestIds.id(901),
            TestIds.id(902),
            "fork",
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
        runtime.createIdleFork(
            baseline.threadId(),
            baseline.turnEndEntryId(),
            fork.sessionId(),
            fork.id(),
            "fork",
            (sessionId, entries) -> {
              throw new AssertionError("replay must not retain resources twice");
            }));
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
                      root.id());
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
                          "private injection",
                          List.of()),
                      T0);
              var output =
                  HarnessRuntimeTestSupport.assistantEntry(tx.nextId(), sessionId, input.id(), T0);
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
        runtime.createIdleFork(
            source.id(),
            source.headEntryId(),
            TestIds.id(980),
            TestIds.id(981),
            "copy",
            (session, entries) -> {});
    var copied = runtime.getThreadHistory(fork.id()).path();
    assertFalse(fork.yoloEnabled());
    assertTrue(copied.systemContext().isEmpty());
    var historicalStart = (TurnStartPayload) copied.entries().get(1).payload();
    assertNull(historicalStart.identity());
    var input = (MessagePayload) copied.entries().get(2).payload();
    assertEquals(AgentMessage.user("shared question"), input.message());
    assertNull(input.injectedContext());
    assertFalse(VisibleHistory.ownsOpenTurnConfiguration(copied, TestIds.id(1)));
  }

  @Test
  void branchCutValidationRequiresATurnEndOnTheSourcePath() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    runtime.validateBranchCut(baseline.threadId(), baseline.turnEndEntryId());
    var error =
        assertThrows(
            DomainException.class,
            () -> runtime.validateBranchCut(baseline.threadId(), baseline.rootEntryId()));
    assertEquals(HarnessConflictReason.INVALID_TURN_END.name(), error.reason());
  }

  @Test
  void idleBranchDistinguishesReusedIdFromDuplicateName() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    var branch =
        runtime.createIdleBranch(
            baseline.threadId(), baseline.turnEndEntryId(), TestIds.id(900), "branch");
    var reusedId =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createIdleBranch(
                    baseline.threadId(), baseline.turnEndEntryId(), branch.id(), "different"));
    assertEquals(HarnessConflictReason.THREAD_ID_REUSED.name(), reusedId.reason());
    var duplicateName =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createIdleBranch(
                    baseline.threadId(), baseline.turnEndEntryId(), TestIds.id(901), "branch"));
    assertEquals(HarnessConflictReason.THREAD_NAME_CONFLICT.name(), duplicateName.reason());
  }
}
