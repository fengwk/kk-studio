package fun.fengwk.kkstudio.harness.runtime;

import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T0;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.T1;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.seedBaseline;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.settings;
import static fun.fengwk.kkstudio.harness.runtime.HarnessRuntimeTestSupport.userMessagePayload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.common.id.UuidOrder;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitFact;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitKind;
import fun.fengwk.kkstudio.harness.api.execution.ExecutionExitState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.join.JoinDelivery;
import fun.fengwk.kkstudio.harness.api.join.ThreadJoin;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.thread.ThreadExecutionControl;
import fun.fengwk.kkstudio.harness.api.thread.ThreadKind;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.codec.ThreadCommandPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.environment.EnvironmentId;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.runtime.driver.DriverRegistry;
import fun.fengwk.kkstudio.harness.runtime.execution.ExecutionExitLedger;
import fun.fengwk.kkstudio.harness.runtime.join.ThreadJoinProjector;
import fun.fengwk.kkstudio.harness.runtime.store.testing.InMemoryHarnessStore;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TurnControlCommands;
import fun.fengwk.kkstudio.harness.runtime.testing.FakeAgentDriver;
import fun.fengwk.kkstudio.harness.runtime.thread.ThreadTreeLocks;
import fun.fengwk.kkstudio.harness.spi.driver.FinalAnswerEntry;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 已闭合 Turn 的正常结算与迟到退出补结算共用 Driver 回答规则，不依赖 Driver 字符串或 rendererKey。 */
class ExecutionExitFinalAnswerTest {

  private static final UUID FIXED_ASSISTANT = new UUID(0xA11CEL, 0L);

  @Test
  void lateExitSettlesSameFinalAnswerRegardlessOfToolRendererKey() {
    SeededRun nativeView = runLateExitScenario("native");
    SeededRun renamedView = runLateExitScenario("renamed-native-card");

    assertEquals(FIXED_ASSISTANT, nativeView.finalAnswerId());
    assertEquals(FIXED_ASSISTANT, renamedView.finalAnswerId());
    assertEquals(nativeView.report(), renamedView.report());
    assertEquals("final native answer", nativeView.report());
  }

  @Test
  void coreDoesNotSkipTailByLocalDriverStringOrNativeRendererKey() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    SeededIds ids = seedClosedTurn(store, root, "local", "native", "answer", false);
    ThreadJoin join = insertJoinAndApplySource(store, root, ids);
    DriverRegistry drivers = new DriverRegistry(new FakeAgentDriver("local"));

    Boolean settled =
        store.transaction(
            tx -> {
              lockChildAndRoot(tx, root, ids.threadId());
              return ExecutionExitLedger.settleClosedTurn(tx, thread(tx, ids.threadId()), drivers);
            });
    assertEquals(Boolean.TRUE, settled);
    ThreadJoin stored = store.transaction(tx -> tx.joins().find(join.invocationId()).orElseThrow());
    assertTrue(stored.matched());
    assertNull(stored.finalAnswerEntryId(), "core never hardcodes local/native tail skipping");
  }

  @Test
  void toolOutputOnlyOrContinuingClosedTurnProducesNoFakeAnswer() {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    SeededIds toolOnly = seedClosedTurn(store, root, "native-agent", "native", null, false);
    ThreadJoin toolOnlyJoin = insertJoinAndApplySource(store, root, toolOnly);
    DriverRegistry drivers =
        new DriverRegistry(
            new FakeAgentDriver("native-agent")
                .withFinalAnswerFunction(FinalAnswerEntry::resolveWithToolTail));

    store.transaction(
        tx -> {
          lockChildAndRoot(tx, root, toolOnly.threadId());
          return ExecutionExitLedger.settleClosedTurn(tx, thread(tx, toolOnly.threadId()), drivers);
        });
    assertTrue(
        store
            .transaction(tx -> tx.joins().find(toolOnlyJoin.invocationId()).orElseThrow())
            .matched());
    assertNull(
        store
            .transaction(tx -> tx.joins().find(toolOnlyJoin.invocationId()).orElseThrow())
            .finalAnswerEntryId());

    InMemoryHarnessStore continuingStore = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline continuingRoot = seedBaseline(continuingStore);
    SeededIds continuing =
        seedClosedTurn(continuingStore, continuingRoot, "native-agent", "native", "partial", true);
    ThreadJoin continuingJoin =
        insertJoinAndApplySource(continuingStore, continuingRoot, continuing);
    Boolean settledContinuing =
        continuingStore.transaction(
            tx -> {
              lockChildAndRoot(tx, continuingRoot, continuing.threadId());
              return ExecutionExitLedger.settleClosedTurn(
                  tx, thread(tx, continuing.threadId()), drivers);
            });
    assertFalse(settledContinuing);
    assertFalse(
        continuingStore
            .transaction(tx -> tx.joins().find(continuingJoin.invocationId()).orElseThrow())
            .matched());
  }

  private SeededRun runLateExitScenario(String toolRendererKey) {
    InMemoryHarnessStore store = new InMemoryHarnessStore();
    HarnessRuntimeTestSupport.Baseline root = seedBaseline(store);
    SeededIds ids =
        seedClosedTurn(
            store, root, "custom-native-driver", toolRendererKey, "final native answer", false);
    ThreadJoin join = insertJoinAndApplySource(store, root, ids);
    UUID executionId = UUID.randomUUID();
    DriverRegistry drivers =
        new DriverRegistry(
            new FakeAgentDriver("custom-native-driver")
                .withFinalAnswerFunction(FinalAnswerEntry::resolveWithToolTail));

    ExecutionExitFact unconfirmed =
        store.transaction(
            tx -> {
              lockChildAndRoot(tx, root, ids.threadId());
              return ExecutionExitLedger.register(
                  tx,
                  executionId,
                  ids.threadId(),
                  UUID.randomUUID(),
                  1,
                  UUID.randomUUID(),
                  ExecutionExitKind.LOCAL_TURN,
                  null,
                  EnvironmentId.of(UUID.randomUUID()),
                  ids.turnStartId());
            });

    // 已闭合普通终态，但物理退出未确认：匹配前仍被退出围栏挡住。
    store.transaction(
        tx -> {
          lockChildAndRoot(tx, root, ids.threadId());
          assertTrue(ExecutionExitLedger.settleClosedTurn(tx, thread(tx, ids.threadId()), drivers));
          return null;
        });
    assertFalse(
        store.transaction(tx -> tx.joins().find(join.invocationId()).orElseThrow()).matched());

    // 迟到退出确认后由同一 settleClosedTurn 补结算。
    store.transaction(
        tx -> {
          lockChildAndRoot(tx, root, ids.threadId());
          var confirmation =
              ExecutionExitLedger.confirm(
                      tx, unconfirmed, ExecutionExitState.REMOTE_ACKNOWLEDGED, tx.now())
                  .orElseThrow();
          ExecutionExitLedger.advanceAfterConfirmation(tx, ids.threadId(), confirmation, drivers);
          return null;
        });

    return store.transaction(
        tx -> {
          ThreadJoin stored = tx.joins().find(join.invocationId()).orElseThrow();
          assertTrue(stored.matched());
          String report = ThreadJoinProjector.INSTANCE.project(tx, stored).orElseThrow().report();
          return new SeededRun(stored.finalAnswerEntryId(), report);
        });
  }

  private record SeededRun(UUID finalAnswerId, String report) {}

  private record SeededIds(
      UUID threadId, UUID turnStartId, UUID assistantId, UUID turnEndId, UUID joinId) {}

  private static void lockChildAndRoot(
      HarnessStore.Transaction tx, HarnessRuntimeTestSupport.Baseline root, UUID childId) {
    ThreadTreeLocks.lockForThread(tx, childId);
    tx.sessions().lockForKeyShare(root.sessionId());
    for (UUID threadId :
        List.of(childId, root.threadId()).stream().sorted(UuidOrder.COMPARATOR).toList()) {
      tx.threads().lock(threadId);
    }
  }

  private static ThreadState thread(HarnessStore.Transaction tx, UUID threadId) {
    return tx.threads().find(threadId).orElseThrow();
  }

  private static SeededIds seedClosedTurn(
      InMemoryHarnessStore store,
      HarnessRuntimeTestSupport.Baseline root,
      String driverId,
      String toolRendererKey,
      String assistantText,
      boolean continueModel) {
    UUID childId = new UUID(0xC111D0L, 1L);
    UUID turnStartId = new UUID(0x7A2757A27L, 1L);
    UUID userId = new UUID(0xA5E2L, 1L);
    UUID assistantId = FIXED_ASSISTANT;
    UUID toolResultId = new UUID(0x7001L, 1L);
    UUID turnEndId = new UUID(0xE2D1L, 1L);
    UUID joinId = new UUID(0x3011L, 1L);

    store.transaction(
        tx -> {
          TurnIdentity base =
              TurnControlCommands.identity(turnStartId, childId, root.rootEntryId(), settings());
          TurnIdentity identity =
              new TurnIdentity(
                  base.turnId(),
                  base.actorId(),
                  base.spaceId(),
                  new TurnIdentity.AgentRef(
                      base.agent().agentId(), base.agent().ownerId(), driverId),
                  base.placement(),
                  base.delegationPath(),
                  base.acceptedHeadEntryId(),
                  base.authorizationEpoch());
          Entry turnStart =
              new Entry(
                  turnStartId,
                  root.sessionId(),
                  root.rootEntryId(),
                  TurnStartPayload.execution(
                      TurnStartReason.INPUT, settings(), childId, null, identity),
                  T1);
          Entry user =
              new Entry(
                  userId,
                  root.sessionId(),
                  turnStartId,
                  new MessagePayload(
                      new AgentMessage(
                          AgentMessageRole.USER, List.of(new TextMessageContent("task input"))),
                      null,
                      null),
                  T1);
          List<AgentMessageContent> assistantContents = new ArrayList<>();
          assistantContents.add(
              new ToolCallMessageContent("call-1", "native_exec", "native", "{}"));
          if (assistantText != null) {
            assistantContents.add(new TextMessageContent(assistantText));
          }
          Entry assistant =
              new Entry(
                  assistantId,
                  root.sessionId(),
                  userId,
                  new MessagePayload(
                      new AgentMessage(AgentMessageRole.ASSISTANT, assistantContents),
                      new AssistantMessageMetadata(
                          GenerationStopReason.COMPLETE,
                          new ModelUsage(10L, 2L, 0L, 0L, Map.of(), 0L, 5L)),
                      null),
                  T1);
          Entry toolResult =
              new Entry(
                  toolResultId,
                  root.sessionId(),
                  assistantId,
                  new MessagePayload(
                      new AgentMessage(
                          AgentMessageRole.TOOL,
                          List.of(
                              new ToolResultMessageContent(
                                  "call-1",
                                  "native_exec",
                                  toolRendererKey,
                                  List.of(new TextMessageContent("native tool output")),
                                  false,
                                  "{}"))),
                      null,
                      new ToolResultMetadata(
                          new UUID(0x10CC0L, 1L),
                          assistantId,
                          0,
                          ToolResultStatus.SUCCEEDED,
                          null,
                          null)),
                  T1);
          tx.entries().insert(turnStart);
          tx.entries().insert(user);
          tx.entries().insert(assistant);
          tx.entries().insert(toolResult);
          tx.entries()
              .insert(
                  new Entry(
                      turnEndId,
                      root.sessionId(),
                      toolResultId,
                      new TurnEndPayload(
                          turnStartId, TurnEndOutcome.COMPLETED, continueModel, null, null),
                      T1));
          tx.threads()
              .insert(
                  new ThreadState(
                      childId,
                      root.sessionId(),
                      root.threadId(),
                      turnEndId,
                      null,
                      "child",
                      root.threadId(),
                      null,
                      ThreadKind.SUBAGENT,
                      null,
                      ThreadExecutionControl.RUNNABLE,
                      0L,
                      2L,
                      0L,
                      T0,
                      T0));
          var payload = userMessagePayload("task");
          tx.commands()
              .insert(
                  List.of(
                      new ThreadCommand(
                          childId,
                          1L,
                          payload,
                          new UUID(0L, 777L),
                          ThreadCommandPayloadJsonCodec.requestHash(payload),
                          null,
                          null,
                          null,
                          T0)));
          return null;
        });
    return new SeededIds(childId, turnStartId, assistantId, turnEndId, joinId);
  }

  private static ThreadJoin insertJoinAndApplySource(
      InMemoryHarnessStore store, HarnessRuntimeTestSupport.Baseline root, SeededIds ids) {
    return store.transaction(
        tx -> {
          tx.threads().lock(ids.threadId());
          tx.commands().loadQueued(ids.threadId());
          ThreadCommand source = tx.commands().find(ids.threadId(), 1L).orElseThrow();
          tx.commands().update(List.of(source.markApplied(ids.turnStartId())));
          ThreadJoin join =
              new ThreadJoin(
                  ids.joinId(),
                  root.threadId(),
                  ids.threadId(),
                  1L,
                  10,
                  0L,
                  null,
                  null,
                  null,
                  T0,
                  T0,
                  JoinDelivery.NOTIFY_PARENT,
                  "Agent task",
                  null);
          tx.joins().insert(join);
          return join;
        });
  }
}
