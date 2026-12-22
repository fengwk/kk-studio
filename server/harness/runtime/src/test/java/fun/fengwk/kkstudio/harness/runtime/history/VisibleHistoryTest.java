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
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.LocalHistorySummary;
import fun.fengwk.kkstudio.harness.api.history.LocalHistorySummary.NativeToolSummary;
import fun.fengwk.kkstudio.harness.api.history.LocalHistorySummary.Presence;
import fun.fengwk.kkstudio.harness.api.history.LocalHistorySummary.Status;
import fun.fengwk.kkstudio.harness.api.history.LocalHistorySummary.Tool;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.RedactedThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;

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
  void publicSystemContainsOnlyUtf8SizesAndPreservesDeltaFacts() {
    var source =
        new SystemPayload(
            Map.of("1-role", "秘密"), List.of("4-skills"), List.of(), List.of("old-tool"), false);
    var visible = VisibleHistory.publicPayload(source);
    assertEquals("1-role", visible.path("sections").get(0).path("name").asText());
    assertEquals(6, visible.path("sections").get(0).path("bytes").asInt());
    assertEquals("4-skills", visible.path("removedSections").get(0).asText());
    assertEquals("old-tool", visible.path("removedTools").get(0).asText());
    assertFalse(visible.path("baseline").asBoolean());
    assertFalse(visible.toString().contains("秘密"));
  }

  @Test
  void systemProjectionPublishesToolNamesWithoutTheirDefinitions() {
    var tool =
        new ProviderToolDefinition(
            "private_tool",
            "秘密说明",
            "{\"type\":\"object\",\"properties\":{},\"required\":[],\"additionalProperties\":false}");
    var visible =
        VisibleHistory.publicPayload(
            new SystemPayload(Map.of("1-role", "角色"), List.of(tool), List.of(), true));
    assertEquals("[{\"name\":\"private_tool\"}]", visible.path("addedTools").toString());
    assertEquals("[]", visible.path("addedHostedTools").toString());
  }

  @Test
  void proxyConflictProjectionUsesLocalCopyInsteadOfStoredText() {
    // An actionable code selects fixed copy even if the stored text contains private details.
    var payload =
        new AssistantErrorPayload(
            new AssistantError(ProviderErrorKind.OUTBOUND_PROXY_CONFLICT.name(), "private details"),
            null);
    assertEquals(
        OutboundProxyConflictException.DIAGNOSTIC,
        VisibleHistory.publicPayload(payload).path("error").path("message").asString());
  }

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
  void localHistoryReplaysSummariesAndNeverReplaysRawInjection() {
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
    var projectedAnswer = message(projected, answer);
    assertEquals(List.of(new TextMessageContent("answer")), projectedAnswer.message().contents());
    assertEquals(
        List.of(
            new NativeToolSummary(
                Tool.SHELL, Presence.RECORDED, Presence.RECORDED, Status.COMPLETED, 0, 1)),
        projectedAnswer.localHistory().nativeTools());
    assertEquals(
        List.of(
            "Native tool operations: 1",
            "- SHELL: COMPLETED; input RECORDED; output RECORDED; file changes: 1; exit code: 0"),
        VisibleHistory.localSummaryLines(projectedAnswer));
    assertTrue(projectedAnswer.nativeToolCalls().isEmpty());
  }

  @Test
  void boundsNativeSummaryAndDiscardsUnrecognizedNativeStrings() {
    var calls =
        new ArrayList<>(
            List.of(
                new NativeToolCall(
                    "private custom name", "{}", null, "private status", null, List.of()),
                new NativeToolCall("Bash", "", "[]", "running", null, List.of()),
                new NativeToolCall("Read", "null", "\"\"", "error", 1, List.of()),
                new NativeToolCall("Edit", "[]", "{}", "cancelled", null, List.of())));
    for (String name :
        List.of("PowerShell", "Write", "Glob", "Grep", "Apply_patch", "Mcp_tool_call")) {
      calls.add(
          new NativeToolCall(name, "secret".repeat(1000), "secret", "completed", null, List.of()));
    }
    while (calls.size() <= LocalHistorySummary.MAX_TOOLS) {
      calls.add(calls.getFirst());
    }
    var source =
        new MessagePayload(
            new AgentMessage(AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
            null,
            null,
            calls);
    var projected = (MessagePayload) VisibleHistory.sharedPayload(source);
    var summary = projected.localHistory();
    assertEquals(calls.size(), summary.nativeToolCallCount());
    assertEquals(LocalHistorySummary.MAX_TOOLS, summary.nativeTools().size());
    assertEquals(
        List.of(
            new NativeToolSummary(
                Tool.OTHER, Presence.EMPTY, Presence.NOT_RECORDED, Status.UNKNOWN, null, 0),
            new NativeToolSummary(
                Tool.BASH, Presence.EMPTY, Presence.EMPTY, Status.RUNNING, null, 0),
            new NativeToolSummary(
                Tool.READ, Presence.NOT_RECORDED, Presence.EMPTY, Status.FAILED, 1, 0),
            new NativeToolSummary(
                Tool.EDIT, Presence.EMPTY, Presence.EMPTY, Status.CANCELLED, null, 0)),
        summary.nativeTools().subList(0, 4));
    assertEquals(
        List.of(Tool.POWERSHELL, Tool.WRITE, Tool.GLOB, Tool.GREP, Tool.APPLY_PATCH, Tool.MCP),
        summary.nativeTools().subList(4, 10).stream().map(NativeToolSummary::toolName).toList());
    var codec = new HistoryEntryPayloadJsonCodec();
    var stored = codec.encodeNode(projected);
    assertFalse(stored.toString().contains("secret"));
    assertFalse(stored.toString().contains("private"));
    assertEquals(projected, codec.decode(projected.type(), stored.toString()));
    assertEquals(projected, VisibleHistory.sharedPayload(projected));
  }

  @Test
  void disclosesOnlyTheFixedSharedContextFact() {
    var source =
        new MessagePayload(
            AgentMessage.user("question"),
            null,
            null,
            "<system-reminder>\nYou are working in a shared ChatSpace. secret\n</system-reminder>\nprivate handoff",
            List.of());
    var projected = (MessagePayload) VisibleHistory.sharedPayload(source);
    assertEquals(new LocalHistorySummary(true, 0, List.of()), projected.localHistory());
    assertEquals(
        List.of("Shared Chat Space context was injected."),
        VisibleHistory.localSummaryLines(projected));
    assertEquals(source.message(), projected.message());
    assertFalse(VisibleHistory.publicPayload(source).toString().contains("secret"));
  }

  @Test
  void keepsToolResultSemanticsWithoutInputReplayReceiptOrNestedDiagnostics() {
    var source =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.TOOL,
                List.of(
                    new ToolResultMessageContent(
                        "call",
                        "tool",
                        "tool",
                        List.of(
                            new TextMessageContent("shared result"),
                            new ThinkingMessageContent("private reasoning")),
                        false,
                        "{}"))),
            null,
            new ToolResultMetadata(
                uuid(4),
                uuid(3),
                "call",
                0,
                ToolResultStatus.SUCCEEDED,
                false,
                null,
                new ToolInputReceipt(uuid(2), "operator", Instant.EPOCH),
                "tool"));
    var projected = VisibleHistory.publicPayload(source).toString();
    assertTrue(projected.contains("shared result"));
    assertFalse(projected.contains("private reasoning"));
    assertFalse(projected.contains("operator"));
  }

  @Test
  void projectsPublicSettingsFailuresAndEmptySharedMessages() {
    var builtin =
        VisibleHistory.publicSelection(
            new ExecutionSelection(
                "builtin", "{\"modelName\":\"m\",\"variant\":null,\"apiKey\":\"secret\"}"));
    assertEquals("{\"modelName\":\"m\",\"variant\":null}", builtin.settingsJson());
    var local =
        VisibleHistory.publicSelection(
            new ExecutionSelection(
                "local", "{\"model\":\"lm\",\"effort\":\"high\",\"secret\":\"x\"}"));
    assertEquals("{\"effort\":\"high\",\"model\":\"lm\"}", local.settingsJson());
    assertEquals(
        "{}",
        VisibleHistory.publicSelection(new ExecutionSelection("other", "{\"secret\":1}"))
            .settingsJson());
    assertEquals(
        "{\"modelName\":\"m\"}",
        VisibleHistory.publicSelection(
                new ExecutionSelection("builtin", "{\"modelName\":\"m\",\"variant\":3}"))
            .settingsJson());
    assertEquals(
        "Execution cancelled", VisibleHistory.publicErrorMessage(AssistantError.CANCELLED_CODE));
    assertEquals("Execution failed", VisibleHistory.publicErrorMessage("OTHER"));
    assertTrue(VisibleHistory.sharedPayload(baseline("private system")) == null);
    assertEquals(
        new RootPayload(VisibleHistory.sharedSettings(BUILTIN)),
        VisibleHistory.sharedPayload(new RootPayload(BUILTIN)));
    assertTrue(
        VisibleHistory.publicPayload(
                new TurnEndPayload(
                    uuid(1), TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP, uuid(2)))
            .path("closeRequestId")
            .isMissingNode());

    var message =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new AttachmentMessageContent(uuid(3)),
                    new RedactedThinkingMessageContent("secret"),
                    new ThinkingMessageContent("private"),
                    new TextMessageContent(""))),
            null,
            null);
    assertEquals(
        List.of(new TextMessageContent(""), new TextMessageContent("[No shared output]")),
        ((MessagePayload) VisibleHistory.sharedPayload(message)).message().contents());
    var aborted =
        new AssistantAbortedPayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("aborted"))));
    assertEquals(
        new AssistantAbortedPayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("aborted")))),
        VisibleHistory.sharedPayload(aborted));
    assertEquals(
        "{}",
        VisibleHistory.publicPayload(
                new NativeCompactionPayload("auto", 1L, 1L, null, null, null, null, null))
            .toString());
  }

  @Test
  void projectsOnlySafeFailureFactsAndHidesNativeCoordinates() {
    var error =
        new AssistantError("PROVIDER_FAILURE", "upstream private error", "native.detail", null);
    var output =
        VisibleHistory.publicPayload(
            new AssistantErrorPayload(
                error, new ModelAttemptSnapshot(1, 2, "partial answer", "private trace")));
    assertEquals("Execution failed", output.path("error").path("message").asString());
    assertFalse(output.toString().contains("native.detail"));
    assertFalse(output.toString().contains("private trace"));
    assertTrue(output.toString().contains("partial answer"));
    assertTrue(
        VisibleHistory.publicPayload(
                new NativeCompactionPayload("auto", 2L, 1L, null, null, "head", "anchor", "tail"))
            .isEmpty());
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
        uuid(102),
        0);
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
