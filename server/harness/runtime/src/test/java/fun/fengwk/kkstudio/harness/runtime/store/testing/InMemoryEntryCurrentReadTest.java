package fun.fengwk.kkstudio.harness.runtime.store.testing;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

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
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 内存窄读取与完整路径同语义，但不通过 loadPath 取得当前状态。 */
class InMemoryEntryCurrentReadTest {

  @Test
  void loadCurrentStopsAtRequiredAnchorsForOpenAndClosedHeads() {
    HarnessStore store = new InMemoryHarnessStore();
    StoreTestSupport.Baseline baseline = StoreTestSupport.seedThreadBaseline(store);
    BranchSettings live = settings("live");
    BranchSettings applied = settings("applied");
    UUID start =
        insert(
            store,
            baseline.sessionId(),
            baseline.rootEntryId(),
            new TurnStartPayload(TurnStartReason.INPUT, live, baseline.threadId()),
            1);
    UUID user = insert(store, baseline.sessionId(), start, userPayload(false), 2);
    UUID end =
        insert(
            store,
            baseline.sessionId(),
            user,
            new TurnEndPayload(start, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
            3);
    UUID settingsEntry =
        insert(
            store, baseline.sessionId(), end, new SettingsPayload(applied, baseline.threadId()), 4);
    UUID head =
        insert(
            store,
            baseline.sessionId(),
            settingsEntry,
            new NativeCompactionPayload("auto", null, 0L, 12L, null),
            5);

    store.transaction(
        tx -> {
          EntryCurrentState closed = tx.entries().loadCurrent(head);
          assertEquals(head, closed.head().id());
          assertEquals(end, closed.headIgnoringTrailingControlEntries().id());
          assertTrue(closed.openTurnStart().isEmpty());
          assertEquals(start, closed.referencedTurnStartEntry().id());
          assertEquals(applied, closed.baseSettings());

          EntryCurrentState open = tx.entries().loadCurrent(user);
          assertEquals(user, open.headIgnoringTrailingControlEntries().id());
          assertEquals(start, open.openTurnStart().orElseThrow().id());
          assertNull(open.referencedTurnStartEntry());
          assertEquals(live, open.baseSettings());
          return null;
        });
  }

  @Test
  void compactionSettingsDoNotReplaceBranchSettings() {
    HarnessStore store = new InMemoryHarnessStore();
    StoreTestSupport.Baseline baseline = StoreTestSupport.seedThreadBaseline(store);
    BranchSettings live = settings("live");
    UUID start =
        insert(
            store,
            baseline.sessionId(),
            baseline.rootEntryId(),
            new TurnStartPayload(TurnStartReason.INPUT, live, baseline.threadId()),
            1);
    UUID user = insert(store, baseline.sessionId(), start, userPayload(false), 2);
    UUID end =
        insert(
            store,
            baseline.sessionId(),
            user,
            new TurnEndPayload(start, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
            3);
    UUID compaction =
        insert(
            store,
            baseline.sessionId(),
            end,
            new CompactionStartPayload(
                CompactionStart.pending(CompactionTrigger.THRESHOLD, baseline.rootEntryId()),
                settings("poison"),
                baseline.threadId(),
                null),
            4);
    UUID summary =
        insert(store, baseline.sessionId(), compaction, new CompactionPayload("summary", null), 5);
    UUID compactionEnd =
        insert(
            store,
            baseline.sessionId(),
            summary,
            new CompactionEndPayload(
                compaction, TurnEndOutcome.CANCELLED, false, TurnEndReason.CANCELLED),
            6);

    EntryCurrentState open = store.transaction(tx -> tx.entries().loadCurrent(compaction));
    assertTrue(open.openTurnStart().isEmpty());
    assertEquals(compaction, open.openCompactionStart().orElseThrow().id());
    assertNull(open.referencedTurnStartEntry());
    assertEquals(live, open.baseSettings());

    EntryCurrentState state = store.transaction(tx -> tx.entries().loadCurrent(compactionEnd));

    assertEquals(compactionEnd, state.headIgnoringTrailingControlEntries().id());
    assertTrue(state.openTurnStart().isEmpty());
    assertTrue(state.openCompactionStart().isEmpty());
    assertNull(state.referencedTurnStartEntry());
    EntryCurrentState fromPath =
        store.transaction(tx -> EntryCurrentState.from(tx.entries().loadPath(compactionEnd)));
    assertEquals(fromPath, state);
    assertEquals(live, state.baseSettings());
  }

  @Test
  void metricsAndAncestorQueriesUseChainMembership() {
    HarnessStore store = new InMemoryHarnessStore();
    StoreTestSupport.Baseline left = StoreTestSupport.seedThreadBaseline(store);
    UUID input =
        insert(
            store,
            left.sessionId(),
            left.rootEntryId(),
            new TurnStartPayload(TurnStartReason.INPUT, settings("live"), left.threadId()),
            1);
    UUID user = insert(store, left.sessionId(), input, userPayload(false), 2);
    UUID assistant = insert(store, left.sessionId(), user, assistantPayload(), 3);
    UUID inputEnd =
        insert(
            store,
            left.sessionId(),
            assistant,
            new TurnEndPayload(input, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
            4);
    UUID continuation =
        insert(
            store,
            left.sessionId(),
            inputEnd,
            new TurnStartPayload(TurnStartReason.CONTINUATION, settings("live"), left.threadId()),
            5);
    UUID continuationEnd =
        insert(
            store,
            left.sessionId(),
            continuation,
            new TurnEndPayload(
                continuation, TurnEndOutcome.CANCELLED, false, TurnEndReason.HISTORY_CUT),
            6);
    UUID stop =
        insert(
            store,
            left.sessionId(),
            continuationEnd,
            new StopPayload(TurnEndReason.USER_STOP, left.threadId()),
            7);
    StoreTestSupport.Baseline right = StoreTestSupport.seedThreadBaseline(store);

    store.transaction(
        tx -> {
          assertEquals(new EntryPathMetrics(2, 1), tx.entries().loadPathMetrics(stop));
          assertTrue(tx.entries().isAncestor(stop, left.rootEntryId()));
          assertTrue(tx.entries().isAncestor(stop, stop));
          assertFalse(tx.entries().isAncestor(stop, right.rootEntryId()));
          assertFalse(tx.entries().isAncestor(stop, id(404L)));
          assertThrows(IllegalArgumentException.class, () -> tx.entries().loadCurrent(id(405L)));
          assertThrows(
              IllegalArgumentException.class, () -> tx.entries().loadPathMetrics(id(405L)));
          assertThrows(
              IllegalArgumentException.class, () -> tx.entries().isAncestor(id(405L), stop));
          return null;
        });
  }

  @Test
  void rootOnlyCurrentStateMatchesRootSettings() {
    HarnessStore store = new InMemoryHarnessStore();
    StoreTestSupport.Baseline baseline = StoreTestSupport.seedThreadBaseline(store);

    EntryCurrentState state =
        store.transaction(tx -> tx.entries().loadCurrent(baseline.rootEntryId()));

    assertEquals(baseline.rootEntryId(), state.head().id());
    assertTrue(state.openTurnStart().isEmpty());
    assertNull(state.referencedTurnStartEntry());
    assertEquals(
        state.baseSettings(),
        store.transaction(tx -> tx.entries().loadBranchSettings(baseline.rootEntryId())));
  }

  private static UUID insert(
      HarnessStore store, UUID sessionId, UUID parentId, EntryPayload payload, int seconds) {
    return store.transaction(
        tx -> {
          UUID entryId = tx.nextId();
          tx.entries()
              .insert(
                  new Entry(
                      entryId,
                      sessionId,
                      parentId,
                      payload,
                      Instant.ofEpochMilli(1000L + seconds * 1000L)));
          return entryId;
        });
  }

  private static MessagePayload userPayload(boolean toolCall) {
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.USER,
            List.of(
                toolCall
                    ? new ToolCallMessageContent("user-call", "bash", "bash", "{}")
                    : new TextMessageContent("hello"))),
        null,
        null);
  }

  private static MessagePayload assistantPayload() {
    return new MessagePayload(
        new AgentMessage(
            AgentMessageRole.ASSISTANT,
            List.of(new ToolCallMessageContent("call-1", "bash", "bash", "{}"))),
        new AssistantMessageMetadata(
            GenerationStopReason.COMPLETE, new ModelUsage(1L, 1L, 0L, 0L, Map.of(), 0L, 2L)),
        null);
  }

  private static BranchSettings settings(String agent) {
    return new BranchSettings(
        UUID.nameUUIDFromBytes(agent.getBytes(StandardCharsets.UTF_8)),
        new ExecutionSelection("fake", "{}"));
  }
}
