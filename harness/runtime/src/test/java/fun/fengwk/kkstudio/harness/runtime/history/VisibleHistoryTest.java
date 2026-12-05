package fun.fengwk.kkstudio.harness.runtime.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.entry.TurnEndOutcome;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class VisibleHistoryTest {
  private static final BranchSettings BUILTIN =
      new BranchSettings(
          "agent", new ExecutionSelection("builtin", "{\"modelName\":\"model\",\"variant\":null}"));
  private static final BranchSettings LOCAL =
      new BranchSettings("local", new ExecutionSelection("local", "{}"));

  @Test
  void branchesWithDifferentActorOwnerOrProviderRebuildOnlySharedContext() {
    // These paths have the same source prefix, but the execution compatibility is branch-local.
    List<Entry> prefix = new ArrayList<>();
    append(prefix, new RootPayload(BUILTIN));
    append(prefix, baseline("old instruction"));
    var original = identity(1, 2, 3, BUILTIN, "first");
    var firstTurn = append(prefix, start(original));
    append(
        prefix,
        new MessagePayload(
            AgentMessage.user("shared input"), null, null, "private injection", List.of()));
    var assistant =
        append(
            prefix,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT,
                    List.of(
                        new TextMessageContent("shared answer"),
                        new ThinkingMessageContent("private reasoning"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null));
    append(prefix, new TurnEndPayload(firstTurn.id(), TurnEndOutcome.COMPLETED, false, null, null));
    for (TurnIdentity next :
        List.of(
            identity(4, 2, 3, BUILTIN, "first"),
            identity(1, 5, 3, BUILTIN, "first"),
            identity(1, 2, 3, BUILTIN, "other"))) {
      List<Entry> entries = new ArrayList<>(prefix);
      append(entries, baseline("current instruction"));
      append(entries, start(next));
      var branch = new EntryPath(entries);
      var projected = VisibleHistory.forExecution(branch, false);
      assertEquals(
          "current instruction", projected.systemContext().orElseThrow().systemInstruction());
      assertEquals(
          List.of(new TextMessageContent("shared answer")),
          message(projected, assistant).message().contents());
      assertTrue(VisibleHistory.ownsOpenTurnConfiguration(branch, next.agent().ownerId()));
      assertFalse(VisibleHistory.ownsOpenTurnConfiguration(branch, uuid(99)));
    }
    append(prefix, start(original));
    var same = new EntryPath(prefix);
    assertSame(same, VisibleHistory.forExecution(same, false));
    assertTrue(VisibleHistory.forExecution(same, true).systemContext().isEmpty());
  }

  @Test
  void localHistoryReplaysNativeCallsAsTextAndNeverReplaysRawInjection() {
    List<Entry> entries = new ArrayList<>();
    append(entries, new RootPayload(LOCAL));
    var turn = append(entries, start(identity(1, 1, 2, LOCAL, "local")));
    var user =
        append(
            entries,
            new MessagePayload(
                AgentMessage.user("question"), null, null, "private reminder", List.of()));
    var answer =
        append(
            entries,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null,
                null,
                List.of(
                    new NativeToolCall(
                        "shell",
                        "private input",
                        "private output",
                        "completed",
                        0,
                        List.of("private path")))));
    append(entries, new TurnEndPayload(turn.id(), TurnEndOutcome.COMPLETED, false, null, null));
    append(entries, start(identity(1, 1, 3, BUILTIN, "builtin")));
    var projected = VisibleHistory.forExecution(new EntryPath(entries), false);
    assertEquals(
        new MessagePayload(AgentMessage.user("question"), null, null), message(projected, user));
    assertEquals(
        List.of(
            new TextMessageContent("answer"), new TextMessageContent("Native tool operations: 1")),
        message(projected, answer).message().contents());
    assertTrue(message(projected, answer).nativeToolCalls().isEmpty());
  }

  private static MessagePayload message(EntryPath path, Entry source) {
    return (MessagePayload)
        path.entries().stream()
            .filter(entry -> entry.id().equals(source.id()))
            .findFirst()
            .orElseThrow()
            .payload();
  }

  private static SystemPayload baseline(String text) {
    return new SystemPayload(Map.of("agent", text), List.of(), List.of(), true);
  }

  private static TurnStartPayload start(TurnIdentity identity) {
    return new TurnStartPayload(
        TurnStartReason.INPUT,
        identity.agent().settings(),
        uuid(101),
        null,
        null,
        null,
        null,
        null,
        identity);
  }

  private static TurnIdentity identity(
      int actor, int owner, int agent, BranchSettings settings, String provider) {
    return new TurnIdentity(
        uuid(100),
        uuid(actor),
        new TurnIdentity.AgentSnapshot(
            uuid(agent),
            uuid(owner),
            "v1",
            settings.execution().driver(),
            settings,
            "{\"provider\":\"" + provider + "\"}"),
        null,
        "grant",
        uuid(102));
  }

  private static Entry append(List<Entry> entries, EntryPayload payload) {
    var entry =
        new Entry(
            uuid(200 + entries.size()),
            uuid(199),
            entries.isEmpty() ? null : entries.getLast().id(),
            payload,
            Instant.EPOCH);
    entries.add(entry);
    return entry;
  }

  private static UUID uuid(int n) {
    return new UUID(0, n);
  }
}
