package fun.fengwk.kkstudio.harness.runtime.history;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeAssistantBlockContent;
import fun.fengwk.kkstudio.harness.api.session.RedactedThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;

import java.util.ArrayList;
import java.util.List;

/** Disclosure policy for the Harness ledger. Callers must authorize access to the source first. */
public final class VisibleHistory {
  private static final HistoryEntryPayloadJsonCodec CODEC = new HistoryEntryPayloadJsonCodec();

  private VisibleHistory() {}

  /** Public wire projection preserves entry coordinates, even for private control nodes. */
  public static ObjectNode publicPayload(EntryPayload source) {
    EntryPayload shared = sharedPayload(source);
    if (shared == null) {
      return JsonNodeFactory.instance.objectNode();
    }
    ObjectNode result = CODEC.encodeNode(shared);
    if (shared instanceof TurnEndPayload) {
      result.remove("closeRequestId");
    }
    return result;
  }

  /** Portable history facts; a null payload denotes an execution-private node, not a message. */
  public static EntryPayload sharedPayload(EntryPayload source) {
    return switch (source) {
      case SystemPayload ignored -> null;
      case NativeCompactionPayload ignored -> null;
      case RootPayload root -> new RootPayload(sharedSettings(root.settings()));
      case SettingsPayload settings -> new SettingsPayload(
          sharedSettings(settings.settings()), settings.ownerThreadId());
      case TurnStartPayload start -> new TurnStartPayload(
          start.reason(),
          sharedSettings(start.settings()),
          start.ownerThreadId(),
          start.contextWindow(),
          start.maxOutputTokens(),
          start.compaction() == null
              ? null
              : CompactionStart.pending(
                  start.compaction().trigger(), start.compaction().cutEntryId()),
          publicExecutedSelection(start),
          null);
      case MessagePayload message -> sharedMessage(message);
      case AssistantAbortedPayload aborted -> new AssistantAbortedPayload(
          sharedMessage(aborted.message(), 0));
      case AssistantErrorPayload error -> new AssistantErrorPayload(
          publicError(error.error()), publicAttempt(error.attempt()));
      case ModelAttemptFailurePayload failure -> new ModelAttemptFailurePayload(
          publicAttempt(failure.attempt()),
          failure.model(),
          failure.requestedAt(),
          publicError(failure.error()),
          failure.retryAt());
      default -> source;
    };
  }

  public static ExecutionSelection publicSelection(ExecutionSelection selection) {
    var source = HarnessJson.STRICT_DECIMAL.readTree(selection.settingsJson());
    var result = JsonNodeFactory.instance.objectNode();
    List<String> fields =
        switch (selection.driver()) {
          case "builtin" -> List.of("modelName", "variant");
          case "local" -> List.of("model", "effort");
          default -> List.of();
        };
    for (String field : fields) {
      var value = source.get(field);
      if (value != null && (value.isString() || value.isNull())) {
        result.set(field, value);
      }
    }
    return new ExecutionSelection(selection.driver(), result.toString());
  }

  private static ExecutionSelection publicExecutedSelection(TurnStartPayload start) {
    if (start.executedSelection() == null) {
      return null;
    }
    ExecutionSelection selection = publicSelection(start.executedSelection());
    return selection.equals(publicSelection(start.settings().execution())) ? null : selection;
  }

  public static BranchSettings sharedSettings(BranchSettings settings) {
    return new BranchSettings(settings.agentName(), publicSelection(settings.execution()));
  }

  public static AssistantError publicError(AssistantError error) {
    return new AssistantError(error.code(), publicErrorMessage(error.code()));
  }

  public static String publicErrorMessage(String code) {
    return AssistantError.CANCELLED_CODE.equals(code) ? "Execution cancelled" : "Execution failed";
  }

  private static ModelAttemptSnapshot publicAttempt(ModelAttemptSnapshot attempt) {
    return attempt == null
        ? null
        : new ModelAttemptSnapshot(attempt.attempt(), attempt.sequence(), attempt.text(), "");
  }

  private static MessagePayload sharedMessage(MessagePayload message) {
    ToolResultMetadata tool = message.toolResultMetadata();
    if (tool != null && tool.inputReceipt() != null) {
      tool =
          new ToolResultMetadata(
              tool.invocationId(),
              tool.assistantEntryId(),
              tool.toolCallId(),
              tool.callIndex(),
              tool.status(),
              tool.synthetic(),
              tool.reason(),
              null,
              tool.toolName());
    }
    // Injected context has no independently shareable fields. Native records are not protocol
    // calls.
    return new MessagePayload(
        sharedMessage(message.message(), message.nativeToolCalls().size()),
        message.assistantMetadata(),
        tool);
  }

  private static AgentMessage sharedMessage(AgentMessage message, int nativeCalls) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (AgentMessageContent content : message.contents()) {
      switch (content) {
        case NativeAssistantBlockContent ignored -> {}
        case RedactedThinkingMessageContent ignored -> {}
        case ThinkingMessageContent ignored -> {}
        case TextMessageContent text -> contents.add(new TextMessageContent(text.text()));
        case ToolCallMessageContent call -> contents.add(
            new ToolCallMessageContent(
                call.toolCallId(),
                call.toolName(),
                call.rendererKey(),
                call.argumentsJson(),
                call.historyAction()));
        default -> contents.add(content);
      }
    }
    if (nativeCalls > 0) {
      contents.add(new TextMessageContent("Native tool operations: " + nativeCalls));
    }
    if (contents.isEmpty()
        || (contents.stream()
            .allMatch(
                content -> content instanceof TextMessageContent text && text.text().isEmpty()))) {
      contents.add(new TextMessageContent("[No shared output]"));
    }
    return new AgentMessage(message.role(), contents);
  }
}
