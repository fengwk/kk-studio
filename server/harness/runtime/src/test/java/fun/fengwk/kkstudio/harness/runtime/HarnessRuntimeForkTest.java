package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.assistantPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.resolvedTurnStartPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.toolResultPayload;
import static fun.fengwk.kkstudio.harness.runtime.store.testing.StoreTestSupport.userMessagePayload;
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
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.JobWaitReminder;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationKind;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.job.JobKind;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.compaction.Compactions;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
  void forkAppliesRegisteredDriverWhitelistAndDropsPrivateReplayData() {
    BranchSettings settings =
        new BranchSettings(
            HarnessRuntimeTestSupport.AGENT_ID,
            new ExecutionSelection("fake", "{\"model\":\"public-model\",\"secret\":\"hidden\"}"));
    UUID sourceSession = TestIds.id(1201);
    UUID sourceThread = TestIds.id(1202);
    UUID rootId = TestIds.id(1203);
    UUID startId = TestIds.id(1204);
    UUID inputId = TestIds.id(1214);
    UUID assistantId = TestIds.id(1205);
    UUID endId = TestIds.id(1206);
    TurnIdentity identity =
        new TurnIdentity(
            TestIds.id(1207),
            TestIds.id(1208),
            TestIds.id(1209),
            new TurnIdentity.AgentRef(settings.agentId(), TestIds.id(1210), "fake"),
            new TurnIdentity.Placement(TestIds.id(1211), TestIds.id(1212), "/work"),
            List.of(),
            0);
    store.transaction(
        tx -> {
          tx.sessions().insert(HarnessRuntimeTestSupport.session(sourceSession));
          tx.entries()
              .insert(new Entry(rootId, sourceSession, null, new RootPayload(settings), T0));
          tx.entries()
              .insert(
                  new Entry(
                      startId,
                      sourceSession,
                      rootId,
                      new TurnStartPayload(TurnStartReason.INPUT, settings, sourceThread, identity),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      inputId,
                      sourceSession,
                      startId,
                      new MessagePayload(AgentMessage.user("public question"), null, null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      assistantId,
                      sourceSession,
                      inputId,
                      new MessagePayload(
                          new AgentMessage(
                              AgentMessageRole.ASSISTANT,
                              List.of(
                                  new TextMessageContent("public answer"),
                                  new ThinkingMessageContent("private reasoning"))),
                          new AssistantMessageMetadata(
                              GenerationStopReason.COMPLETE,
                              new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                          null),
                      T0));
          tx.entries()
              .insert(
                  new Entry(
                      endId,
                      sourceSession,
                      assistantId,
                      HarnessRuntimeTestSupport.turnEndEntry(
                              TestIds.id(1213), sourceSession, assistantId, T0, startId, true)
                          .payload(),
                      T0));
          tx.threads().insert(HarnessRuntimeTestSupport.thread(sourceThread, sourceSession, endId));
          return null;
        });
    HarnessRuntime customRuntime =
        new HarnessRuntime(
            store,
            new DriverRegistry(
                new FakeAgentDriver("fake").withPublicSettingFields(Set.of("model"))),
            HarnessRuntimeTestSupport.DEFAULT_COMPACTION_PROVIDER);

    ThreadState fork =
        customRuntime.createForkedSession(
            TestIds.id(1220),
            TestIds.id(1221),
            "fork",
            sourceThread,
            endId,
            ignored -> {},
            (sessionId, entries) -> {});

    EntryPath copied = store.transaction(tx -> tx.entries().loadPath(fork.headEntryId()));
    assertEquals("{\"model\":\"public-model\"}", copied.baseSettings().execution().settingsJson());
    for (Entry entry : copied.entries()) {
      assertFalse(entry.toString().contains("hidden"));
      assertFalse(entry.toString().contains("private reasoning"));
      if (entry.payload() instanceof TurnStartPayload start) {
        assertNull(start.identity());
      }
    }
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
                      new UUID(0L, 999L),
                      new TurnIdentity.AgentRef(
                          settings.agentId(), tx.nextId(), settings.execution().driver()),
                      null,
                      List.of(),
                      0);
              var start =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      system.id(),
                      new TurnStartPayload(TurnStartReason.INPUT, settings, threadId, identity),
                      T0);
              var input =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      start.id(),
                      new MessagePayload(AgentMessage.user("shared question"), null, null),
                      T0);
              var assistant = HarnessRuntimeTestSupport.assistantPayload();
              var output =
                  new Entry(
                      tx.nextId(),
                      sessionId,
                      input.id(),
                      new MessagePayload(assistant.message(), assistant.assistantMetadata(), null),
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
    var output = (MessagePayload) copied.entries().get(3).payload();
    assertTrue(VisibleHistory.requestSummary(copied, context -> true).isEmpty());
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
            new CompactionStartPayload(
                CompactionStart.pending(CompactionTrigger.THRESHOLD, end.id()),
                settings,
                sourceThread,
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
            new CompactionEndPayload(compressionStart.id(), TurnEndOutcome.COMPLETED, true, null),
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
                  tx, targetSession, targetRoot.id(), path, T0, driver -> Set.of());
            });

    assertEquals(7, copied.size());
    var copiedStart = (TurnStartPayload) copied.get(0).payload();
    var copiedCompaction = (CompactionStartPayload) copied.get(4).payload();
    assertNull(copiedStart.identity());
    assertNull(copiedCompaction.identity());
    assertEquals(copied.get(3).id(), copiedCompaction.compaction().cutEntryId());
    CompactionEndPayload copiedEnd = (CompactionEndPayload) copied.getLast().payload();
    assertEquals(copied.get(4).id(), copiedEnd.compactionStartEntryId());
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
            new CompactionStartPayload(
                CompactionStart.nativeRequest(), settings, sourceThread, null),
            T0);
    var nativeAudit =
        new Entry(
            TestIds.id(1110),
            sourceSession,
            nativeStart.id(),
            new NativeCompactionPayload("manual", 100L, 50L, 50L, 10L),
            T0);
    var nativeEnd =
        new Entry(
            TestIds.id(1111),
            sourceSession,
            nativeAudit.id(),
            new CompactionEndPayload(nativeStart.id(), TurnEndOutcome.COMPLETED, false, null),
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
                  tx, targetSession, targetRoot.id(), path, T0, driver -> Set.of());
            });

    assertEquals(4, copied.size());
    assertTrue(
        copied.stream().noneMatch(entry -> entry.payload() instanceof NativeCompactionPayload));
    assertTrue(
        copied.stream().noneMatch(entry -> entry.payload() instanceof CompactionStartPayload));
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
          ThreadState source = tx.threads().find(baseline.threadId()).orElseThrow();
          return NewExecutionRoots.requireTurnEndCut(tx, source, baseline.turnEndEntryId());
        });
    var error =
        assertThrows(
            DomainException.class,
            () ->
                store.transaction(
                    tx -> {
                      ThreadState source = tx.threads().find(baseline.threadId()).orElseThrow();
                      return NewExecutionRoots.requireTurnEndCut(
                          tx, source, baseline.rootEntryId());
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

  /**
   * 测试意图：同一条历史混合多次摘要压缩、原生压缩、取消的压缩回合、回合间通知与 SETTINGS、带工具结果的回合后， 在压缩之后的不同切点 Fork 及再次 Fork 时，跨 Entry
   * 引用全部指向新会话内的新 Entry，有效模型上下文与来源一致。
   */
  @Test
  void forkClosureSurvivesMixedCompactionsReferencesAndSecondFork() {
    UUID sourceSession = TestIds.id(2000);
    UUID owner = TestIds.id(2001);
    UUID rootId = TestIds.id(2002);
    List<UUID> forkCuts = new ArrayList<>();
    store.transaction(
        tx -> {
          tx.sessions().insert(HarnessRuntimeTestSupport.session(sourceSession));
          tx.entries().insert(HarnessRuntimeTestSupport.rootEntry(rootId, sourceSession));
          List<Entry> path = new ArrayList<>(List.of(tx.entries().find(rootId).orElseThrow()));
          BranchSettings settings = HarnessRuntimeTestSupport.settings();

          // Turn A 带工具调用与工具结果，稍后成为第一次摘要压缩的 cutEntryId 所属回合。
          UUID startA = appendTurnStart(tx, path, settings, owner, null, sourceSession);
          append(tx, path, sourceSession, userMessagePayload());
          UUID assistantA = append(tx, path, sourceSession, assistantPayload("call-a"));
          append(
              tx,
              path,
              sourceSession,
              toolResultPayload(UUID.randomUUID(), assistantA, 0, "call-a"));
          UUID endA =
              appendEnd(tx, path, sourceSession, startA, TurnEndOutcome.COMPLETED, false, null);

          append(tx, path, sourceSession, budgetNotification(owner, 1));
          append(tx, path, sourceSession, new SettingsPayload(settings, owner));

          UUID startB = appendTurnStart(tx, path, settings, owner, null, sourceSession);
          append(tx, path, sourceSession, userMessagePayload());
          UUID assistantB = append(tx, path, sourceSession, assistantPayload("call-b"));
          append(
              tx,
              path,
              sourceSession,
              toolResultPayload(UUID.randomUUID(), assistantB, 0, "call-b"));
          appendEnd(tx, path, sourceSession, startB, TurnEndOutcome.COMPLETED, false, null);

          // 第一次摘要压缩 C1：切点为 A 的 TURN_END。
          UUID c1Start =
              appendTurnStart(
                  tx,
                  path,
                  settings,
                  owner,
                  CompactionStart.pending(CompactionTrigger.THRESHOLD, endA),
                  sourceSession);
          append(tx, path, sourceSession, new CompactionPayload("summary one", null));
          UUID c1End =
              appendCompactionEnd(
                  tx, path, sourceSession, c1Start, TurnEndOutcome.COMPLETED, true, null);
          forkCuts.add(c1End);

          // 原生压缩回合夹在两次摘要压缩之间，必须整段不进入 Fork。
          UUID nativeStart =
              appendTurnStart(
                  tx, path, settings, owner, CompactionStart.nativeRequest(), sourceSession);
          append(
              tx, path, sourceSession, new NativeCompactionPayload("manual", 100L, 50L, 50L, 10L));
          appendCompactionEnd(
              tx, path, sourceSession, nativeStart, TurnEndOutcome.COMPLETED, false, null);

          UUID startC = appendTurnStart(tx, path, settings, owner, null, sourceSession);
          append(tx, path, sourceSession, userMessagePayload());
          UUID assistantC = append(tx, path, sourceSession, assistantPayload("call-c"));
          append(
              tx,
              path,
              sourceSession,
              toolResultPayload(UUID.randomUUID(), assistantC, 0, "call-c"));
          UUID endC =
              appendEnd(tx, path, sourceSession, startC, TurnEndOutcome.COMPLETED, false, null);
          forkCuts.add(endC);

          // 被取消的摘要压缩回合：有 cutEntryId 但无 CompactionPayload，不应成为摘要来源。
          UUID cancelledStart =
              appendTurnStart(
                  tx,
                  path,
                  settings,
                  owner,
                  CompactionStart.pending(CompactionTrigger.USER_REQUEST, endC),
                  sourceSession);
          appendCompactionEnd(
              tx,
              path,
              sourceSession,
              cancelledStart,
              TurnEndOutcome.CANCELLED,
              false,
              TurnEndReason.CANCELLED);

          append(tx, path, sourceSession, budgetNotification(owner, 2));

          // 第二次摘要压缩 C2：切点落在 C1 的 TURN_END（或其后回合末端，由路径切点决定）。
          UUID c2Start =
              appendTurnStart(
                  tx,
                  path,
                  settings,
                  owner,
                  CompactionStart.pending(CompactionTrigger.USER_REQUEST, endC),
                  sourceSession);
          append(tx, path, sourceSession, new CompactionPayload("summary two", null));
          appendCompactionEnd(
              tx, path, sourceSession, c2Start, TurnEndOutcome.COMPLETED, false, null);

          UUID startD = appendTurnStart(tx, path, settings, owner, null, sourceSession);
          append(tx, path, sourceSession, userMessagePayload());
          UUID assistantD = append(tx, path, sourceSession, assistantPayload("call-d"));
          append(
              tx,
              path,
              sourceSession,
              toolResultPayload(UUID.randomUUID(), assistantD, 0, "call-d"));
          UUID endD =
              appendEnd(tx, path, sourceSession, startD, TurnEndOutcome.COMPLETED, false, null);
          forkCuts.add(endD);
          return null;
        });

    for (int index = 0; index < forkCuts.size(); index++) {
      final UUID cutId = forkCuts.get(index);
      EntryPath source = store.transaction(tx -> tx.entries().loadPath(cutId));
      EntryPath firstFork = copyToNewSession(source, 5000 + index * 10);
      assertForkMatchesSource(source, firstFork, sourceIdsOf(source));

      // 对 Fork 出的新 Thread 再按同一 head 切点做一次 Fork。
      EntryPath secondFork = copyToNewSession(firstFork, 5001 + index * 10);
      assertForkMatchesSource(firstFork, secondFork, sourceIdsOf(source));
    }
  }

  private EntryPath copyToNewSession(EntryPath sourceCutPath, int idSeed) {
    return store.transaction(
        tx -> {
          UUID targetSession = TestIds.id(idSeed);
          UUID targetRoot = TestIds.id(idSeed + 1);
          tx.sessions().insert(HarnessRuntimeTestSupport.session(targetSession));
          tx.entries()
              .insert(
                  new Entry(
                      targetRoot,
                      targetSession,
                      null,
                      new RootPayload(
                          VisibleHistory.sharedSettings(
                              sourceCutPath.baseSettings(), driver -> Set.of())),
                      T0));
          List<Entry> copied =
              SessionForkCopy.copyEffectiveContext(
                  tx, targetSession, targetRoot, sourceCutPath, T0, driver -> Set.of());
          assertFalse(copied.isEmpty());
          UUID headId = copied.getLast().id();
          return tx.entries().loadPath(headId);
        });
  }

  private static void assertForkMatchesSource(
      EntryPath source, EntryPath fork, Set<UUID> priorGenerationSourceIds) {
    List<Entry> entries = fork.entries();
    UUID targetSession = fork.root().sessionId();
    assertFalse(targetSession.equals(source.root().sessionId()));

    Map<UUID, Entry> byId = new HashMap<>();
    for (Entry entry : entries) {
      assertEquals(targetSession, entry.sessionId());
      assertFalse(priorGenerationSourceIds.contains(entry.id()));
      assertNull(byId.put(entry.id(), entry));
    }
    assertEquals(1, entries.stream().filter(e -> e.payload().type().isRoot()).count());

    for (Entry entry : entries) {
      EntryPayload payload = entry.payload();
      assertFalse(payload instanceof NativeCompactionPayload);
      if (payload instanceof TurnEndPayload end) {
        assertCopiedRef(end.turnStartEntryId(), byId, targetSession, source);
      }
      if (payload instanceof TurnStartPayload start) {
        assertNull(start.identity());
      }
      if (payload instanceof CompactionStartPayload start) {
        assertNull(start.identity());
        assertEquals(CompactionMode.SUMMARY, start.compaction().mode());
        assertCopiedRef(start.compaction().cutEntryId(), byId, targetSession, source);
      }
      if (payload instanceof CompactionEndPayload end) {
        assertCopiedRef(end.compactionStartEntryId(), byId, targetSession, source);
      }
      if (payload instanceof MessagePayload message && message.toolResultMetadata() != null) {
        ToolResultMetadata metadata = message.toolResultMetadata();
        assertCopiedRef(metadata.assistantEntryId(), byId, targetSession, source);
      }
    }
    assertEquals(visibleContextAfterLatestCut(source), visibleContextAfterLatestCut(fork));
  }

  private static void assertCopiedRef(
      UUID ref, Map<UUID, Entry> byId, UUID targetSession, EntryPath source) {
    Entry target = byId.get(ref);
    assertNotNullEntry(target, ref, source);
    assertEquals(targetSession, target.sessionId());
  }

  private static void assertNotNullEntry(Entry target, UUID ref, EntryPath source) {
    if (target == null || source.entries().stream().anyMatch(e -> e.id().equals(ref))) {
      throw new AssertionError("reference points outside new fork entries: " + ref);
    }
  }

  private static Set<UUID> sourceIdsOf(EntryPath path) {
    Set<UUID> ids = new HashSet<>();
    for (Entry entry : path.entries()) {
      ids.add(entry.id());
    }
    return ids;
  }

  private static List<Object> visibleContextAfterLatestCut(EntryPath path) {
    List<Entry> entries = path.entries();
    var latest = Compactions.latestComplete(path);
    int cutIndex =
        latest.map(turn -> indexOfEntry(entries, turn.freezing().cutEntryId())).orElse(0);
    List<Object> context = new ArrayList<>();
    context.add(latest.map(turn -> turn.result().summaryText()).orElse(null));
    boolean inCompaction = false;
    for (int i = cutIndex; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof CompactionStartPayload) {
        inCompaction = true;
        continue;
      }
      if (payload instanceof CompactionEndPayload) {
        inCompaction = false;
        continue;
      }
      if (!inCompaction && payload instanceof MessagePayload message) {
        context.add(message.message());
      } else if (!inCompaction && payload instanceof NotificationPayload) {
        context.add(payload);
      }
    }
    return context;
  }

  private static int indexOfEntry(List<Entry> entries, UUID id) {
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(id)) {
        return i;
      }
    }
    return -1;
  }

  private static NotificationPayload budgetNotification(UUID owner, int used) {
    return new NotificationPayload(
        UUID.randomUUID(),
        NotificationKind.JOB_WAIT_REMINDER,
        owner,
        null,
        new JobWaitReminder(
            used, List.of(new JobWaitReminder.Item("job", JobKind.SHELL, 20, "Shell job"))));
  }

  private static UUID append(
      HarnessStore.Transaction tx, List<Entry> path, UUID sessionId, EntryPayload payload) {
    UUID id = tx.nextId();
    Entry entry = new Entry(id, sessionId, path.getLast().id(), payload, T0);
    tx.entries().insert(entry);
    path.add(entry);
    return id;
  }

  private static UUID appendCompactionEnd(
      HarnessStore.Transaction tx,
      List<Entry> path,
      UUID sessionId,
      UUID compactionStartId,
      TurnEndOutcome outcome,
      boolean continueModel,
      TurnEndReason reason) {
    return append(
        tx,
        path,
        sessionId,
        new CompactionEndPayload(compactionStartId, outcome, continueModel, reason));
  }

  private static UUID appendEnd(
      HarnessStore.Transaction tx,
      List<Entry> path,
      UUID sessionId,
      UUID turnStartId,
      TurnEndOutcome outcome,
      boolean continueModel,
      TurnEndReason reason) {
    return append(
        tx, path, sessionId, new TurnEndPayload(turnStartId, outcome, continueModel, reason));
  }

  private static UUID appendTurnStart(
      HarnessStore.Transaction tx,
      List<Entry> path,
      BranchSettings settings,
      UUID owner,
      CompactionStart compaction,
      UUID sessionId) {
    return append(
        tx,
        path,
        sessionId,
        compaction == null
            ? resolvedTurnStartPayload(owner)
            : new CompactionStartPayload(compaction, settings, owner, null));
  }

  @Test
  void pureStopControlBoundaryIsNotForkCutAndPriorTurnEndForkExcludesTrailingStop() {
    var baseline = HarnessRuntimeTestSupport.seedContinuationChain(store, true);
    int turnsBefore =
        store
            .transaction(tx -> tx.entries().loadPathMetrics(baseline.turnEndEntryId()))
            .turnCount();
    runtime.stopRoot(baseline.threadId());
    ThreadState stopped =
        store.transaction(tx -> tx.threads().find(baseline.threadId()).orElseThrow());
    EntryPath stoppedPath = store.transaction(tx -> tx.entries().loadPath(stopped.headEntryId()));
    assertTrue(stoppedPath.head().payload() instanceof StopPayload);
    assertEquals(stoppedPath.head().id(), stoppedPath.headIgnoringTrailingControlEntries().id());
    assertEquals(
        turnsBefore,
        store.transaction(tx -> tx.entries().loadPathMetrics(stopped.headEntryId())).turnCount());

    // 纯控制 STOP 不能成为可恢复的模型切点 / Fork 切点。
    DomainException error =
        assertThrows(
            DomainException.class,
            () ->
                runtime.createForkedSession(
                    TestIds.id(911),
                    TestIds.id(912),
                    "fork-at-stop",
                    baseline.threadId(),
                    stopped.headEntryId(),
                    ignored -> {},
                    (sessionId, entries) -> {}));
    assertEquals(HarnessConflictReason.INVALID_TURN_END.name(), error.reason());

    // 在之前真实闭合 TURN_END 处 Fork 仍然可用，且不携带切点之后的 STOP 控制边界。
    var fork =
        runtime.createForkedSession(
            TestIds.id(913),
            TestIds.id(914),
            "fork-before-stop",
            baseline.threadId(),
            baseline.turnEndEntryId(),
            ignored -> {},
            (sessionId, entries) -> {});
    EntryPath forkPath = store.transaction(tx -> tx.entries().loadPath(fork.headEntryId()));
    assertFalse(forkPath.entries().stream().anyMatch(e -> e.payload() instanceof StopPayload));
    assertTrue(forkPath.head().payload() instanceof TurnEndPayload);
  }
}
