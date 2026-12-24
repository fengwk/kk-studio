package fun.fengwk.kkstudio.harness.runtime.compaction;

import static fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.AudioMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ImageMessageContent;
import fun.fengwk.kkstudio.harness.api.session.JsonMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ResourceMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.session.VideoMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class CompactionPlannerTest {

  private static final BranchSettings SETTINGS =
      new BranchSettings(
          UUID.nameUUIDFromBytes("agent".getBytes(StandardCharsets.UTF_8)),
          new ExecutionSelection("fake", "{}"));
  private static final Instant NOW = Instant.ofEpochSecond(1000L);
  private static final long CONTEXT_WINDOW = 200L;

  @Test
  void plansOnlyAtAClosedTurnBoundaryAndLeavesRecentTurnsInTheMainThread() {
    PathBuilder path = new PathBuilder();
    path.turn("turn 1");
    path.turn("turn 2");
    path.turn("turn 3");

    CompactionPreparation preparation =
        new CompactionPlanner(new CompactionConfig(75))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW)
            .orElseThrow();

    assertEquals(id(5L), preparation.cutEntryId());
    // 切点必须是完整 turn 的边界，而不是 turn 内部。
    assertInstanceOf(
        TurnEndPayload.class,
        path.path().entries().stream()
            .filter(entry -> entry.id().equals(preparation.cutEntryId()))
            .findFirst()
            .orElseThrow()
            .payload());
  }

  @Test
  void protectsAnOversizedLatestModelCallTurn() {
    PathBuilder path = new PathBuilder();
    path.turn("older");
    path.turn("x".repeat(2_000));

    CompactionPreparation preparation =
        new CompactionPlanner(new CompactionConfig(20_000))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, 100L)
            .orElseThrow();

    assertEquals(id(5L), preparation.cutEntryId());
  }

  @Test
  void returnsEmptyWhenNoCompletedTurnCanBeSummarized() {
    PathBuilder path = new PathBuilder();
    path.turn("only turn");

    assertTrue(
        new CompactionPlanner(new CompactionConfig(1))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, 2L)
            .isEmpty());
  }

  @Test
  void rejectsAnOpenTurnInsteadOfChoosingAnInteriorCut() {
    PathBuilder path = new PathBuilder();
    path.turn("completed");
    path.startTurn("unfinished");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompactionPlanner(new CompactionConfig(1))
                .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW));
  }

  @Test
  void cutsOnlyHistoryAfterTheLatestCompleteCompaction() {
    // History before the previous cut is already in the earlier summary: a new cut must come after
    // it.
    PathBuilder path = new PathBuilder();
    path.turn("turn 1");
    path.turn("turn 2");
    path.turn("turn 3");
    path.compaction(id(9L));
    path.turn("turn 4");
    path.turn("turn 5");

    assertEquals(
        id(16L),
        new CompactionPlanner(new CompactionConfig(75))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW)
            .orElseThrow()
            .cutEntryId());
    // keepRecent = min(20,000, 200 / 2) keeps everything after the previous cut: nothing to
    // compact.
    assertTrue(
        new CompactionPlanner(new CompactionConfig(20_000))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW)
            .isEmpty());
  }

  @Test
  void returnsEmptyWhenNoModelCallFollowsThePreviousCut() {
    // Right after a compaction that cut at the head there is no new model call to compact.
    PathBuilder path = new PathBuilder();
    path.turn("turn 1");
    path.turn("turn 2");
    path.compaction(id(9L));

    assertTrue(
        new CompactionPlanner(new CompactionConfig(1))
            .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW)
            .isEmpty());
  }

  /**
   * 测试意图：回合 A、B、C 后首次压缩切在 A 后，再新增回合 D 时，二次压缩（手动与阈值触发）的新切点绝不早于首次压缩回合的结束/结果位置，
   * 确保从该切点派生的压缩子分支路径包含首次压缩回合及其摘要。
   */
  @Test
  void secondCompactionAfterAddingTurnDNeverPrecedesFirstCompactionTurnEnd() {
    PathBuilder path = new PathBuilder();
    path.turn("turn A");
    UUID cutAfterA = path.path().head().id();
    path.turn("turn B");
    path.turn("turn C");

    CompactionPlanner planner = new CompactionPlanner(new CompactionConfig(75));
    assertEquals(
        cutAfterA,
        planner
            .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW)
            .orElseThrow()
            .cutEntryId());

    path.compaction(cutAfterA, "summary after A");
    UUID firstCompactionTurnEndId = path.path().head().id();

    // 首次压缩刚结束、尚未新增模型调用回合时，不能回切到首次压缩回合之前的回合 B/C 边界。
    assertTrue(planner.prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW).isEmpty());

    path.turn("turn D");
    EntryPath fullPath = path.path();
    CompactionTurns.CompactionTurn firstComplete =
        CompactionTurns.latestComplete(fullPath).orElseThrow();

    for (CompactionTrigger trigger :
        List.of(
            CompactionTrigger.THRESHOLD,
            CompactionTrigger.MANUAL,
            CompactionTrigger.USER_REQUEST)) {
      UUID secondCutId =
          planner.prepare(fullPath, trigger, CONTEXT_WINDOW).orElseThrow().cutEntryId();
      assertEquals(firstCompactionTurnEndId, secondCutId);
      int secondCutIndex = entryIndex(fullPath, secondCutId);
      assertTrue(secondCutIndex > firstComplete.resultIndex());
      assertTrue(secondCutIndex >= firstComplete.endIndex());

      // 派生压缩子分支以 secondCutId 为起点，必须完整看到首次压缩回合及其摘要。
      EntryPath childPrefix = new EntryPath(fullPath.entries().subList(0, secondCutIndex + 1));
      assertEquals(
          "summary after A",
          CompactionTurns.latestComplete(childPrefix).orElseThrow().result().summaryText());
    }
  }

  /** 测试意图：首次压缩已覆盖其前全部回合时，仅新增单轮 D 没有可额外摘要的旧对话，返回 empty 保留最新回合 D。 */
  @Test
  void returnsEmptyWhenOnlyNewestTurnExistsAfterFullCompaction() {
    PathBuilder path = new PathBuilder();
    path.turn("turn A");
    path.turn("turn B");
    UUID cutAfterB = path.path().head().id();
    path.compaction(cutAfterB, "summary after B");
    path.turn("x".repeat(2_000));

    assertTrue(
        new CompactionPlanner(new CompactionConfig(75))
            .prepare(path.path(), CompactionTrigger.USER_REQUEST, CONTEXT_WINDOW)
            .isEmpty());
  }

  @Test
  void rejectsCorruptCompactionCutReferenceNotOnCurrentPath() {
    PathBuilder path = new PathBuilder();
    path.turn("turn A");
    path.compaction(id(9_999L), "corrupt");
    path.turn("turn B");

    assertThrows(
        IllegalStateException.class,
        () ->
            new CompactionPlanner(new CompactionConfig(1))
                .prepare(path.path(), CompactionTrigger.THRESHOLD, CONTEXT_WINDOW));
  }

  private static int entryIndex(EntryPath path, UUID entryId) {
    List<Entry> entries = path.entries();
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(entryId)) {
        return i;
      }
    }
    throw new AssertionError("missing entry " + entryId);
  }

  @Test
  void rejectsANonPositiveContextWindow() {
    PathBuilder path = new PathBuilder();
    path.turn("turn");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CompactionPlanner(new CompactionConfig(1))
                .prepare(path.path(), CompactionTrigger.THRESHOLD, 0L));
  }

  @Test
  void estimatesTextTokensDeterministically() {
    assertEquals(25L, TokenEstimator.estimateTextTokens("x".repeat(100)));
  }

  @Test
  void estimatesStructuredAndMediaContentsDeterministically() {
    AgentMessageContent image = new ImageMessageContent("image/png", "image-source");
    AgentMessageContent audio = new AudioMessageContent("audio/mpeg", "audio-source");
    AgentMessageContent video = new VideoMessageContent("video/mp4", "video-source");
    AgentMessageContent resource =
        ResourceMessageContent.media(id(200L), "resource.bin", "preview", null);
    Entry assistant =
        new Entry(
            id(2L),
            id(100L),
            id(1L),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(
                        new TextMessageContent("abcd"),
                        new ThinkingMessageContent("efgh"),
                        new JsonMessageContent("{\"x\":1}"),
                        new ToolCallMessageContent("call-1", "tool", "tool", "{}"),
                        image,
                        audio,
                        video,
                        resource)),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                null),
            NOW);
    Entry toolResult =
        new Entry(
            id(3L),
            id(100L),
            id(2L),
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.TOOL,
                    List.of(
                        new ToolResultMessageContent(
                            "call-1",
                            "tool",
                            "tool",
                            List.of(
                                new TextMessageContent("ijkl"),
                                new JsonMessageContent("{\"y\":2}"),
                                image,
                                audio,
                                video,
                                resource),
                            false,
                            "{}"))),
                null,
                new ToolResultMetadata(
                    id(9302L),
                    id(2L),
                    "call-1",
                    0,
                    ToolResultStatus.SUCCEEDED,
                    false,
                    null,
                    null,
                    null)),
            NOW);

    assertEquals(4_806L, TokenEstimator.estimateTokens(assistant));
    assertEquals(4_803L, TokenEstimator.estimateTokens(toolResult));
  }

  private static final class PathBuilder {
    private final List<Entry> entries = new ArrayList<>();
    private long nextId = 1L;
    private long openTurnStart;

    PathBuilder() {
      entries.add(new Entry(id(nextId++), id(100L), null, new RootPayload(SETTINGS), NOW));
    }

    PathBuilder turn(String userText) {
      startTurn(fixedLength(userText));
      assistant(fixedLength("reply"));
      closeTurn();
      return this;
    }

    PathBuilder startTurn(String userText) {
      openTurnStart = nextId++;
      entries.add(
          new Entry(
              id(openTurnStart),
              id(100L),
              parentId(),
              new TurnStartPayload(TurnStartReason.INPUT, SETTINGS, id(200L)),
              NOW));
      entries.add(
          new Entry(
              id(nextId++),
              id(100L),
              id(openTurnStart),
              new MessagePayload(
                  new AgentMessage(
                      AgentMessageRole.USER, List.of(new TextMessageContent(userText))),
                  null,
                  null),
              NOW));
      return this;
    }

    PathBuilder assistant(String text) {
      entries.add(
          new Entry(
              id(nextId++),
              id(100L),
              parentId(),
              new MessagePayload(
                  new AgentMessage(
                      AgentMessageRole.ASSISTANT, List.of(new TextMessageContent(text))),
                  new AssistantMessageMetadata(
                      GenerationStopReason.COMPLETE,
                      new ModelUsage(1L, 2L, 0L, 0L, Map.of(), 0L, 3L)),
                  null),
              NOW));
      return this;
    }

    PathBuilder closeTurn() {
      entries.add(
          new Entry(
              id(nextId++),
              id(100L),
              parentId(),
              new TurnEndPayload(id(openTurnStart), TurnEndOutcome.COMPLETED, false, null, null),
              NOW));
      return this;
    }

    /** A completed compaction turn whose summary replaces the history up to {@code cutEntryId}. */
    PathBuilder compaction(UUID cutEntryId) {
      return compaction(cutEntryId, "summary");
    }

    PathBuilder compaction(UUID cutEntryId, String summaryText) {
      long start = nextId++;
      entries.add(
          new Entry(
              id(start),
              id(100L),
              parentId(),
              new TurnStartPayload(
                  TurnStartReason.COMPACTION,
                  SETTINGS,
                  id(200L),
                  CompactionStart.pending(CompactionTrigger.MANUAL, cutEntryId),
                  null),
              NOW));
      entries.add(
          new Entry(
              id(nextId++), id(100L), parentId(), new CompactionPayload(summaryText, null), NOW));
      entries.add(
          new Entry(
              id(nextId++),
              id(100L),
              parentId(),
              new TurnEndPayload(id(start), TurnEndOutcome.COMPLETED, true, null, null),
              NOW));
      return this;
    }

    EntryPath path() {
      return new EntryPath(entries);
    }

    private UUID parentId() {
      return entries.getLast().id();
    }

    private static String fixedLength(String value) {
      return value + "x".repeat(Math.max(0, 100 - value.length()));
    }
  }
}
