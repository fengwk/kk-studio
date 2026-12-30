package fun.fengwk.kkstudio.harness.runtime.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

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
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalStatus;
import fun.fengwk.kkstudio.harness.api.history.RequestSummaryMessage;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.StopPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.ToolResultStatus;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndReason;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.api.session.AssistantMessageMetadata;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.RedactedThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.api.tool.ToolInputReceipt;
import fun.fengwk.kkstudio.harness.model.ModelUsage;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;
import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;
import fun.fengwk.kkstudio.harness.model.provider.ProviderToolDefinition;
import fun.fengwk.kkstudio.harness.runtime.store.testing.TestIds;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

class VisibleHistoryTest {
  private static final BranchSettings BUILTIN =
      new BranchSettings(
          TestIds.id(900L),
          new ExecutionSelection("builtin", "{\"modelId\":\"model\",\"variant\":null}"));
  private static final BranchSettings LOCAL =
      new BranchSettings(TestIds.id(902L), new ExecutionSelection("local", "{}"));

  @Test
  void sharedNativeToolDetailsRemainVisibleWithoutPrivateReasoning() {
    var call =
        new ToolCallMessageContent(
            "call", "Bash", "native", "{\"command\":\"pwd\"}", "Print directory");
    var source =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(
                    new TextMessageContent("answer"),
                    new ThinkingMessageContent("private reasoning"),
                    call)),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
            null);
    var projected = (MessagePayload) VisibleHistory.sharedPayload(source);
    assertEquals(List.of(new TextMessageContent("answer"), call), projected.message().contents());
    assertFalse(VisibleHistory.publicPayload(source).toString().contains("private reasoning"));
    assertEquals(projected, VisibleHistory.sharedPayload(projected));
  }

  @Test
  void publicSystemContainsOnlyUtf8SizesAndPreservesDeltaFacts() {
    var source =
        new SystemPayload(
            Map.of("1-role", "秘密"),
            List.of("4-skills"),
            List.of(),
            List.of("old-tool"),
            List.of(),
            List.of(),
            false);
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
    var original = identity(1, 2, 3, BUILTIN);
    var firstTurn = append(prefix, start(original));
    append(prefix, new MessagePayload(AgentMessage.user("shared input"), null, null));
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
    append(prefix, new TurnEndPayload(firstTurn.id(), TurnEndOutcome.COMPLETED, false, null));
    TurnIdentity differentPlacement =
        new TurnIdentity(
            uuid(100),
            uuid(1),
            uuid(79),
            new TurnIdentity.AgentRef(uuid(3), uuid(2), BUILTIN.execution().driver()),
            new TurnIdentity.Placement(uuid(80), uuid(78), "/other"),
            List.of(),
            0);
    TurnIdentity differentEnvironmentOwner =
        new TurnIdentity(
            uuid(100),
            uuid(1),
            uuid(79),
            new TurnIdentity.AgentRef(uuid(3), uuid(2), BUILTIN.execution().driver()),
            new TurnIdentity.Placement(uuid(77), uuid(80), "/"),
            List.of(),
            0);
    TurnIdentity differentSpace =
        new TurnIdentity(
            uuid(100),
            uuid(1),
            uuid(80),
            new TurnIdentity.AgentRef(uuid(3), uuid(2), BUILTIN.execution().driver()),
            new TurnIdentity.Placement(uuid(77), uuid(78), "/"),
            List.of(),
            0);
    TurnIdentity differentDelegationPath =
        new TurnIdentity(
            uuid(100),
            uuid(1),
            uuid(79),
            new TurnIdentity.AgentRef(uuid(3), uuid(2), BUILTIN.execution().driver()),
            new TurnIdentity.Placement(uuid(77), uuid(78), "/"),
            List.of(uuid(10)),
            0);
    for (TurnIdentity next :
        List.of(
            identity(4, 2, 3, BUILTIN),
            identity(1, 5, 3, BUILTIN),
            identity(1, 2, 9, BUILTIN),
            differentPlacement,
            differentEnvironmentOwner,
            differentSpace,
            differentDelegationPath)) {
      List<Entry> entries = new ArrayList<>(prefix);
      append(entries, baseline("current instruction"));
      append(entries, start(next));
      var branch = new EntryPath(entries);
      var projected = VisibleHistory.forExecution(branch, true);
      assertEquals(
          "current instruction", projected.systemContext().orElseThrow().systemInstruction());
      assertEquals(
          List.of(new TextMessageContent("shared answer")),
          message(projected, assistant).message().contents());
      assertTrue(VisibleHistory.requestSummary(branch, next::equals).isPresent());
      assertTrue(VisibleHistory.requestSummary(branch, original::equals).isEmpty());
    }
    append(prefix, start(original));
    var same = new EntryPath(prefix);
    assertSame(same, VisibleHistory.forExecution(same, true));
    assertTrue(VisibleHistory.forExecution(same, false).systemContext().isEmpty());
  }

  @Test
  void delegatedSubagentReusesPrivateHistoryAcrossParentTurns() {
    List<Entry> entries = new ArrayList<>();
    append(entries, new RootPayload(BUILTIN));
    var firstStart = append(entries, start(delegatedIdentity(uuid(1))));
    append(entries, new MessagePayload(AgentMessage.user("question"), null, null));
    var assistant =
        append(
            entries,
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
    append(entries, new TurnEndPayload(firstStart.id(), TurnEndOutcome.COMPLETED, false, null));
    append(entries, start(delegatedIdentity(uuid(3))));
    var projected = VisibleHistory.forExecution(new EntryPath(entries), true);
    assertEquals(
        List.of(
            new TextMessageContent("shared answer"),
            new ThinkingMessageContent("private reasoning")),
        message(projected, assistant).message().contents());
    var noPrivateReplay = VisibleHistory.forExecution(new EntryPath(entries), false);
    assertEquals(
        List.of(new TextMessageContent("shared answer")),
        message(noPrivateReplay, assistant).message().contents());
  }

  @Test
  void nativeLaunchWithoutModelTurnBreaksPrivateReplayWhenReturningToBuiltin() {
    List<Entry> entries = new ArrayList<>();
    append(entries, new RootPayload(BUILTIN));
    append(entries, baseline("old Builtin instruction"));
    var builtin = identity(1, 2, 900, BUILTIN);
    var first = append(entries, start(builtin));
    append(entries, new MessagePayload(AgentMessage.user("first question"), null, null));
    var assistant =
        append(
            entries,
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
    append(entries, new TurnEndPayload(first.id(), TurnEndOutcome.COMPLETED, false, null));

    var local =
        new TurnIdentity(
            TestIds.id(103),
            builtin.actorId(),
            builtin.spaceId(),
            new TurnIdentity.AgentRef(LOCAL.agentId(), builtin.agent().ownerId(), "local"),
            builtin.placement(),
            List.of(),
            0);
    var nativeInput = AgentMessage.user("native question");
    var threadId = ((TurnStartPayload) first.payload()).ownerThreadId();
    append(entries, baseline("Local instruction"));
    append(entries, NativeLaunchPayload.execution(local, LOCAL, threadId, List.of(nativeInput)));
    append(
        entries,
        NativeTerminalPayload.execution(
            local,
            threadId,
            NativeTerminalStatus.FAILED,
            new AssistantError("LOCAL_EXECUTION_FAILED", "startup failed"),
            List.of()));
    append(
        entries,
        start(
            new TurnIdentity(
                TestIds.id(104),
                builtin.actorId(),
                builtin.spaceId(),
                builtin.agent(),
                builtin.placement(),
                List.of(),
                0)));

    var projected = VisibleHistory.forExecution(new EntryPath(entries), true);

    assertTrue(projected.systemContext().isEmpty());
    assertEquals(
        List.of(new TextMessageContent("shared answer")),
        message(projected, assistant).message().contents());
    assertEquals(List.of(nativeInput), HistoryBodyMessages.bodyMessages(projected.entries()));
  }

  @Test
  void localMessagesReplayAcrossDrivers() {
    List<Entry> entries = new ArrayList<>();
    append(entries, new RootPayload(LOCAL));
    var turn = append(entries, start(identity(1, 1, 2, LOCAL)));
    var user = append(entries, new MessagePayload(AgentMessage.user("question"), null, null));
    var answer =
        append(
            entries,
            new MessagePayload(
                new AgentMessage(
                    AgentMessageRole.ASSISTANT, List.of(new TextMessageContent("answer"))),
                new AssistantMessageMetadata(
                    GenerationStopReason.COMPLETE,
                    new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
                null));
    append(entries, new TurnEndPayload(turn.id(), TurnEndOutcome.COMPLETED, false, null));
    append(entries, start(identity(1, 1, 3, BUILTIN)));
    var projected = VisibleHistory.forExecution(new EntryPath(entries), true);
    assertEquals(
        new MessagePayload(AgentMessage.user("question"), null, null), message(projected, user));
    var projectedAnswer = message(projected, answer);
    assertEquals(List.of(new TextMessageContent("answer")), projectedAnswer.message().contents());
    assertEquals(projectedAnswer, VisibleHistory.sharedPayload(projectedAnswer));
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
                0,
                ToolResultStatus.SUCCEEDED,
                null,
                new ToolInputReceipt(TestIds.key(2), uuid(99), Instant.EPOCH)));
    var publicPayload = VisibleHistory.publicPayload(source);
    var projected = publicPayload.toString();
    assertTrue(projected.contains("shared result"));
    assertFalse(projected.contains("private reasoning"));
    assertFalse(projected.contains("operator"));
    assertFalse(projected.contains(uuid(99).toString()));
    assertTrue(publicPayload.path("toolResultMetadata").path("inputReceipt").isNull());
    assertNull(
        ((MessagePayload) VisibleHistory.sharedPayload(source))
            .toolResultMetadata()
            .inputReceipt());
    assertFalse(publicPayload.path("toolResultMetadata").has("toolCallId"));
    assertFalse(publicPayload.path("toolResultMetadata").has("synthetic"));
  }

  @Test
  void projectsPublicSettingsFailuresAndEmptySharedMessages() {
    var builtinWhitelist = Set.of("modelId", "variant");
    var localWhitelist = Set.of("model", "effort");
    var builtin =
        VisibleHistory.publicSelection(
            new ExecutionSelection(
                "builtin", "{\"modelId\":\"m\",\"variant\":null,\"apiKey\":\"secret\"}"),
            builtinWhitelist);
    assertEquals("{\"modelId\":\"m\",\"variant\":null}", builtin.settingsJson());
    var local =
        VisibleHistory.publicSelection(
            new ExecutionSelection(
                "local", "{\"model\":\"lm\",\"effort\":\"high\",\"secret\":\"x\"}"),
            localWhitelist);
    assertEquals("{\"effort\":\"high\",\"model\":\"lm\"}", local.settingsJson());
    assertEquals(
        "{}",
        VisibleHistory.publicSelection(new ExecutionSelection("other", "{\"secret\":1}"), Set.of())
            .settingsJson());
    assertEquals(
        "{\"modelId\":\"m\"}",
        VisibleHistory.publicSelection(
                new ExecutionSelection("builtin", "{\"modelId\":\"m\",\"variant\":3}"),
                builtinWhitelist)
            .settingsJson());
    Function<String, Set<String>> whitelists =
        driver -> driver.equals("builtin") ? builtinWhitelist : Set.of();
    assertEquals(
        "Execution cancelled", VisibleHistory.publicErrorMessage(AssistantError.CANCELLED_CODE));
    assertEquals("Execution failed", VisibleHistory.publicErrorMessage("OTHER"));
    assertTrue(VisibleHistory.sharedPayload(baseline("private system")) == null);
    assertEquals(
        new RootPayload(VisibleHistory.sharedSettings(BUILTIN, whitelists)),
        VisibleHistory.sharedPayload(new RootPayload(BUILTIN), whitelists));
    var defaultSharedRoot = (RootPayload) VisibleHistory.sharedPayload(new RootPayload(BUILTIN));
    assertEquals("{}", defaultSharedRoot.settings().execution().settingsJson());
    assertTrue(
        VisibleHistory.publicPayload(
                new TurnEndPayload(uuid(1), TurnEndOutcome.STOPPED, false, TurnEndReason.USER_STOP))
            .path("closeRequestId")
            .isMissingNode());
    assertEquals(
        "{\"reason\":\"USER_STOP\",\"ownerThreadId\":\"" + uuid(9) + "\"}",
        VisibleHistory.publicPayload(new StopPayload(TurnEndReason.USER_STOP, uuid(9))).toString());
    assertEquals(
        new StopPayload(TurnEndReason.ACCESS_REVOKED, uuid(9)),
        VisibleHistory.sharedPayload(new StopPayload(TurnEndReason.ACCESS_REVOKED, uuid(9))));

    var message =
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.USER,
                List.of(
                    new AttachmentMessageContent(uuid(3), null),
                    new RedactedThinkingMessageContent("secret", null),
                    new ThinkingMessageContent("private"),
                    new TextMessageContent(""))),
            null,
            null);
    assertEquals(
        List.of(new TextMessageContent(""), new TextMessageContent("[No shared output]")),
        ((MessagePayload) VisibleHistory.sharedPayload(message)).message().contents());
    var empty =
        new MessagePayload(
            new AgentMessage(AgentMessageRole.USER, List.of(new TextMessageContent(""))),
            null,
            null);
    assertEquals(
        List.of(new TextMessageContent("")),
        ((MessagePayload) VisibleHistory.sharedPayload(empty)).message().contents());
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
        VisibleHistory.publicPayload(new NativeCompactionPayload("auto", 1L, 1L, null, null))
            .toString());
  }

  @Test
  void projectsOnlySafeFailureFactsAndHidesNativeCoordinates() {
    var error = new AssistantError("PROVIDER_FAILURE", "upstream private error");
    var output =
        VisibleHistory.publicPayload(
            new AssistantErrorPayload(
                error, new ModelAttemptSnapshot(1, 2, "partial answer", "private trace")));
    assertEquals("Execution failed", output.path("error").path("message").asString());
    assertFalse(output.toString().contains("upstream private error"));
    assertFalse(output.toString().contains("private trace"));
    assertTrue(output.toString().contains("partial answer"));
    assertTrue(
        VisibleHistory.publicPayload(new NativeCompactionPayload("auto", 2L, 1L, null, null))
            .isEmpty());
  }

  @Test
  void requestSummaryReturnsTypedMessageFacts() {
    List<Entry> entries = new ArrayList<>();
    append(entries, new RootPayload(BUILTIN));
    append(entries, baseline("private instruction"));
    append(entries, start(identity(1, 2, 3, BUILTIN)));
    append(entries, new MessagePayload(AgentMessage.user("first"), null, null));
    append(
        entries,
        new MessagePayload(
            new AgentMessage(
                AgentMessageRole.ASSISTANT,
                List.of(new TextMessageContent("a"), new TextMessageContent("b"))),
            new AssistantMessageMetadata(
                GenerationStopReason.COMPLETE, new ModelUsage(0, 0, 0, 0, Map.of(), null, null)),
            null));

    assertEquals(
        List.of(
            new RequestSummaryMessage(AgentMessageRole.USER, 1),
            new RequestSummaryMessage(AgentMessageRole.ASSISTANT, 2)),
        VisibleHistory.requestSummary(new EntryPath(entries), context -> true).orElseThrow());
    assertTrue(VisibleHistory.requestSummary(new EntryPath(entries), context -> false).isEmpty());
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
        new BranchSettings(identity.agent().agentId(), null),
        uuid(101),
        identity);
  }

  private static TurnIdentity delegatedIdentity(Long controlId) {
    return new TurnIdentity(
        controlId,
        uuid(1),
        uuid(79),
        new TurnIdentity.AgentRef(uuid(3), uuid(2), BUILTIN.execution().driver()),
        new TurnIdentity.Placement(uuid(77), uuid(78), "/"),
        List.of(uuid(10), uuid(11)),
        0);
  }

  private static TurnIdentity identity(int actor, int owner, int agent, BranchSettings settings) {
    return new TurnIdentity(
        uuid(100),
        uuid(actor),
        uuid(79),
        new TurnIdentity.AgentRef(uuid(agent), uuid(owner), settings.execution().driver()),
        new TurnIdentity.Placement(uuid(77), uuid(78), "/"),
        List.of(),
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

  private static Long uuid(int n) {
    return TestIds.id(n);
  }
}
