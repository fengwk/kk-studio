package fun.fengwk.kkstudio.harness.runtime.history;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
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
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeToolCall;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.AttachmentMessageContent;
import fun.fengwk.kkstudio.harness.api.session.NativeAssistantBlockContent;
import fun.fengwk.kkstudio.harness.api.session.RedactedThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.TextMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ThinkingMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolCallMessageContent;
import fun.fengwk.kkstudio.harness.api.session.ToolResultMessageContent;
import fun.fengwk.kkstudio.harness.codec.HistoryEntryPayloadJsonCodec;
import fun.fengwk.kkstudio.harness.model.HarnessJson;
import fun.fengwk.kkstudio.harness.model.provider.OutboundProxyConflictException;
import fun.fengwk.kkstudio.harness.model.provider.ProviderErrorKind;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Disclosure policy for the Harness ledger. Callers must authorize access to the source first. */
public final class VisibleHistory {
  private static final HistoryEntryPayloadJsonCodec CODEC = new HistoryEntryPayloadJsonCodec();

  private VisibleHistory() {}

  /**
   * Owner-scoped request diagnostics. Use structure rather than trying to redact arbitrary prompt,
   * tool or Provider text, which may contain secrets even in the owner's view.
   */
  public static Optional<ObjectNode> requestSummary(EntryPath path, UUID viewerId) {
    EntryPath requestPath = requestSummaryPath(path, viewerId).orElse(null);
    if (requestPath == null) {
      return Optional.empty();
    }
    var result = JsonNodeFactory.instance.objectNode();
    var messages = result.putArray("messages");
    for (Entry entry : requestPath.entries()) {
      if (entry.payload() instanceof MessagePayload source) {
        MessagePayload shared = sharedMessage(source);
        messages
            .addObject()
            .put("role", shared.message().role().name())
            .put("contentCount", shared.message().contents().size());
      }
    }
    return Optional.of(result);
  }

  /** Restricts a compaction summary to its frozen cut, after authorizing the request owner. */
  private static Optional<EntryPath> requestSummaryPath(EntryPath path, UUID viewerId) {
    if (!ownsOpenTurnConfiguration(path, viewerId)) {
      return Optional.empty();
    }
    TurnStartPayload start = (TurnStartPayload) path.openTurnStart().orElseThrow().payload();
    if (start.reason() != TurnStartReason.COMPACTION) {
      return Optional.of(path);
    }
    if (start.compaction().mode() != CompactionMode.SUMMARY) {
      return Optional.empty();
    }
    List<Entry> entries = path.entries();
    for (int i = 1; i < entries.size(); i++) {
      Entry entry = entries.get(i);
      if (entry.id().equals(start.compaction().cutEntryId())
          && entry.payload() instanceof TurnEndPayload) {
        return Optional.of(new EntryPath(entries.subList(0, i + 1)));
      }
    }
    return Optional.empty();
  }

  /**
   * An authenticated viewer may inspect diagnostic facts only for their own frozen configuration.
   */
  public static boolean ownsOpenTurnConfiguration(EntryPath path, UUID viewerId) {
    TurnIdentity identity = openIdentity(path);
    return identity != null && identity.agent().ownerId().equals(viewerId);
  }

  /**
   * Internal model input: only the uninterrupted compatible suffix may carry private replay data.
   * SYSTEM belongs to its immediate child TURN_START, not to the preceding turn. A model group can
   * change Providers without a new TURN_START, so it always rebuilds from shared semantics and the
   * current request spec.
   */
  public static EntryPath forExecution(EntryPath path, boolean modelGroup) {
    TurnIdentity current = openIdentity(path);
    if (current == null) {
      // Identity-less requests are internal; the platform resolver cannot admit one. Do not
      // inherit frozen platform history into such a request.
      if (path.entries().stream()
          .noneMatch(
              entry ->
                  entry.payload() instanceof TurnStartPayload start && start.identity() != null)) {
        return path;
      }
    }
    List<Entry> entries = path.entries();
    int sharedThrough = 0;
    boolean incompatible = false;
    for (int i = 1; i < entries.size(); i++) {
      if (entries.get(i).payload() instanceof TurnStartPayload start) {
        incompatible = !sameExecution(current, start.identity());
      }
      if (incompatible && !(entries.get(i).payload() instanceof SystemPayload)) {
        sharedThrough = i;
      }
    }
    List<Entry> projected = new ArrayList<>(entries.size());
    projected.add(path.root());
    boolean hasBaseline = false;
    for (int i = 1; i < entries.size(); i++) {
      Entry entry = entries.get(i);
      EntryPayload payload = entry.payload();
      if (payload instanceof SystemPayload system) {
        if (modelGroup
            || i <= sharedThrough
            || i + 1 >= entries.size()
            || !(entries.get(i + 1).payload() instanceof TurnStartPayload start)
            || !sameExecution(current, start.identity())
            || (!system.baseline() && !hasBaseline)) {
          continue;
        }
        hasBaseline = true;
      } else if (modelGroup || i <= sharedThrough) {
        if (payload instanceof MessagePayload message) {
          payload = sharedMessage(message);
        } else if (payload instanceof AssistantAbortedPayload) {
          payload = sharedPayload(payload);
        }
      }
      projected.add(
          new Entry(
              entry.id(), entry.sessionId(), projected.getLast().id(), payload, entry.createdAt()));
    }
    return projected.equals(entries) ? path : new EntryPath(projected);
  }

  private static TurnIdentity openIdentity(EntryPath path) {
    return path.openTurnStart()
        .map(entry -> ((TurnStartPayload) entry.payload()).identity())
        .orElse(null);
  }

  private static boolean sameExecution(TurnIdentity current, TurnIdentity source) {
    return current != null
        && source != null
        && current.actorId().equals(source.actorId())
        && current.agent().equals(source.agent())
        && Objects.equals(current.placement(), source.placement())
        && current.authorizationSource().equals(source.authorizationSource());
  }

  /** Public wire projection preserves entry coordinates, even for private control nodes. */
  public static ObjectNode publicPayload(EntryPayload source) {
    if (source instanceof SystemPayload system) {
      ObjectNode result = CODEC.encodeNode(system);
      var sections = result.putArray("sections");
      system
          .sections()
          .forEach(
              (name, text) ->
                  sections
                      .addObject()
                      .put("name", name)
                      .put("bytes", text.getBytes(StandardCharsets.UTF_8).length));
      // 工具说明与参数结构可能含私有内容，对外只给名称。
      var tools = result.putArray("addedTools");
      system.addedTools().forEach(tool -> tools.addObject().put("name", tool.name()));
      var hosted = result.putArray("addedHostedTools");
      system.addedHostedTools().forEach(tool -> hosted.addObject().put("name", tool.name()));
      return result;
    }
    EntryPayload shared = sharedPayload(source);
    if (shared == null) {
      return JsonNodeFactory.instance.objectNode();
    }
    ObjectNode result = CODEC.encodeNode(shared);
    // Local history has a typed projection beside this generic payload on transport DTOs.
    result.remove("localHistory");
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
              : start.compaction().mode() == CompactionMode.NATIVE
                  ? CompactionStart.nativeRequest()
                  : CompactionStart.pending(
                      start.compaction().trigger(), start.compaction().cutEntryId()),
          publicExecutedSelection(start),
          null);
      case MessagePayload message -> sharedMessage(message);
      case AssistantAbortedPayload aborted -> new AssistantAbortedPayload(
          sharedMessage(aborted.message()));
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

  private static AssistantError publicError(AssistantError error) {
    return new AssistantError(error.code(), publicErrorMessage(error.code()));
  }

  public static String publicErrorMessage(String code) {
    // Only render local copy for recognized codes; never use the stored exception text.
    if (ProviderErrorKind.OUTBOUND_PROXY_CONFLICT.name().equals(code)) {
      return OutboundProxyConflictException.DIAGNOSTIC;
    }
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
    return new MessagePayload(
        sharedMessage(message.message()),
        message.assistantMetadata(),
        tool,
        null,
        List.of(),
        localSummary(message));
  }

  /** Projects raw Local records once; Fork stores only the result and can project it again. */
  public static LocalHistorySummary localSummary(MessagePayload message) {
    if (message.localHistory() != null) {
      return message.localHistory();
    }
    var calls = message.nativeToolCalls();
    if (!calls.isEmpty()) {
      return new LocalHistorySummary(
          false,
          calls.size(),
          calls.stream()
              .limit(LocalHistorySummary.MAX_TOOLS)
              .map(VisibleHistory::nativeSummary)
              .toList());
    }
    String context = message.injectedContext();
    // The producer's fixed introduction is shareable. None of its interpolated fields, or
    // appended handoff/private instructions, have disclosure provenance in the raw string.
    if (context != null
        && context.startsWith("<system-reminder>\nYou are working in a shared ChatSpace. ")
        && context.contains("\n</system-reminder>")) {
      return new LocalHistorySummary(true, 0, List.of());
    }
    return null;
  }

  private static NativeToolSummary nativeSummary(NativeToolCall call) {
    Tool tool =
        switch (call.toolName().toLowerCase(Locale.ROOT)) {
          case "shell", "commandexecution", "command_execution", "exec_command" -> Tool.SHELL;
          case "bash" -> Tool.BASH;
          case "powershell" -> Tool.POWERSHELL;
          case "read", "read_file" -> Tool.READ;
          case "write", "write_file" -> Tool.WRITE;
          case "edit", "edit_file", "replace" -> Tool.EDIT;
          case "glob" -> Tool.GLOB;
          case "grep" -> Tool.GREP;
          case "apply_patch", "filechange", "file_change" -> Tool.APPLY_PATCH;
          case "mcptoolcall", "mcp_tool_call" -> Tool.MCP;
          default -> Tool.OTHER;
        };
    Status status =
        switch (call.status()) {
          case "running", "in_progress" -> Status.RUNNING;
          case "ok", "completed", "success", "succeeded" -> Status.COMPLETED;
          case "failed", "error" -> Status.FAILED;
          case "cancelled", "canceled", "aborted" -> Status.CANCELLED;
          default -> Status.UNKNOWN;
        };
    return new NativeToolSummary(
        tool,
        presence(call.input()),
        presence(call.output()),
        status,
        call.exitCode(),
        call.fileChanges().size());
  }

  private static Presence presence(String value) {
    return value == null || "null".equals(value)
        ? Presence.NOT_RECORDED
        : value.isEmpty() || "{}".equals(value) || "[]".equals(value) || "\"\"".equals(value)
            ? Presence.EMPTY
            : Presence.RECORDED;
  }

  /** The same safe facts in text for Markdown and for cross-driver model history. */
  public static List<String> localSummaryLines(MessagePayload message) {
    var summary = localSummary(message);
    if (summary == null) {
      return List.of();
    }
    if (summary.sharedContextInjected()) {
      return List.of("Shared Chat Space context was injected.");
    }
    var lines = new ArrayList<String>();
    lines.add("Native tool operations: " + summary.nativeToolCallCount());
    for (var tool : summary.nativeTools()) {
      lines.add(
          "- %s: %s; input %s; output %s; file changes: %d%s"
              .formatted(
                  tool.toolName(),
                  tool.status(),
                  tool.inputSummary(),
                  tool.outputSummary(),
                  tool.fileChangeCount(),
                  tool.exitCode() == null ? "" : "; exit code: " + tool.exitCode()));
    }
    return List.copyOf(lines);
  }

  private static AgentMessage sharedMessage(AgentMessage message) {
    return new AgentMessage(message.role(), sharedContents(message.contents()));
  }

  private static List<AgentMessageContent> sharedContents(List<AgentMessageContent> source) {
    List<AgentMessageContent> contents = new ArrayList<>();
    for (AgentMessageContent content : source) {
      switch (content) {
        case AttachmentMessageContent
        ignored -> {} // Only retained Resource references are portable.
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
        case ToolResultMessageContent result -> contents.add(
            new ToolResultMessageContent(
                result.toolCallId(),
                result.toolName(),
                result.rendererKey(),
                sharedContents(result.contents()),
                result.error(),
                result.detailsJson()));
        default -> contents.add(content);
      }
    }
    if (contents.isEmpty()
        || (contents.stream()
            .allMatch(
                content -> content instanceof TextMessageContent text && text.text().isEmpty()))) {
      contents.add(new TextMessageContent("[No shared output]"));
    }
    return contents;
  }
}
