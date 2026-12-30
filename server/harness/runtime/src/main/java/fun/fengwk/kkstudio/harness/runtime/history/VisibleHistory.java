package fun.fengwk.kkstudio.harness.runtime.history;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import fun.fengwk.kkstudio.common.json.JsonCodecSupport;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.ExecutionSelection;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantError;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.HistoryStartPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptSnapshot;
import fun.fengwk.kkstudio.harness.api.history.NativeCompactionPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.RequestSummaryMessage;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.SystemPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnIdentity;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/** Disclosure policy for the Harness ledger. Callers must authorize access to the source first. */
public final class VisibleHistory {
  private static final HistoryEntryPayloadJsonCodec CODEC = new HistoryEntryPayloadJsonCodec();

  private VisibleHistory() {}

  /**
   * Owner-scoped request diagnostics. Use structure rather than trying to redact arbitrary prompt,
   * tool or Provider text, which may contain secrets even in the owner's view.
   */
  public static Optional<List<RequestSummaryMessage>> requestSummary(
      EntryPath path, Predicate<TurnIdentity> mayInspect) {
    EntryPath requestPath = requestSummaryPath(path, mayInspect).orElse(null);
    if (requestPath == null) {
      return Optional.empty();
    }
    List<RequestSummaryMessage> messages = new ArrayList<>();
    List<Entry> entries = requestPath.entries();
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).payload() instanceof MessagePayload source) {
        MessagePayload shared = sharedMessage(source);
        messages.add(
            new RequestSummaryMessage(shared.message().role(), shared.message().contents().size()));
      }
      for (AgentMessage body : HistoryBodyMessages.sharedBodyMessages(entries, i)) {
        messages.add(new RequestSummaryMessage(body.role(), body.contents().size()));
      }
    }
    return Optional.of(List.copyOf(messages));
  }

  /** Restricts a compaction summary to its frozen cut, after authorizing the request owner. */
  private static Optional<EntryPath> requestSummaryPath(
      EntryPath path, Predicate<TurnIdentity> mayInspect) {
    Entry open = path.openTurnStart().or(() -> path.openCompactionStart()).orElse(null);
    if (open == null || !(open.payload() instanceof HistoryStartPayload start)) {
      return Optional.empty();
    }
    TurnIdentity identity = start.identity();
    if (identity == null || !mayInspect.test(identity)) {
      return Optional.empty();
    }
    if (start instanceof TurnStartPayload) {
      return Optional.of(path);
    }
    CompactionStartPayload compactionStart = (CompactionStartPayload) start;
    if (compactionStart.compaction().mode() != CompactionMode.SUMMARY) {
      return Optional.empty();
    }
    List<Entry> entries = path.entries();
    for (int i = 1; i < entries.size(); i++) {
      Entry entry = entries.get(i);
      if (entry.id().equals(compactionStart.compaction().cutEntryId())
          && (entry.payload() instanceof TurnEndPayload
              || entry.payload() instanceof CompactionEndPayload)) {
        return Optional.of(new EntryPath(entries.subList(0, i + 1)));
      }
    }
    return Optional.empty();
  }

  /**
   * Internal model input: only the uninterrupted compatible suffix may carry private replay data
   * when the caller allows private replay. SYSTEM belongs to its immediate child TURN_START, not to
   * the preceding turn; when private replay is disallowed, all model input is rebuilt from shared
   * semantics and the current request spec.
   */
  public static EntryPath forExecution(EntryPath path, boolean allowPrivateReplay) {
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
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof TurnStartPayload start) {
        incompatible = !sameExecution(current, start.identity());
      } else if (payload instanceof NativeLaunchPayload) {
        // Native execution can end without producing a TURN_START, but still breaks replay.
        incompatible = true;
      }
      if (incompatible && !(payload instanceof SystemPayload)) {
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
        if (!allowPrivateReplay
            || i <= sharedThrough
            || i + 1 >= entries.size()
            || !(entries.get(i + 1).payload() instanceof TurnStartPayload start)
            || !sameExecution(current, start.identity())
            || (!system.baseline() && !hasBaseline)) {
          continue;
        }
        hasBaseline = true;
      } else if (!allowPrivateReplay || i <= sharedThrough) {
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
        .or(() -> path.openCompactionStart())
        .map(entry -> ((HistoryStartPayload) entry.payload()).identity())
        .orElse(null);
  }

  private static boolean sameExecution(TurnIdentity current, TurnIdentity source) {
    return current != null
        && source != null
        && current.spaceId().equals(source.spaceId())
        && current.actorId().equals(source.actorId())
        && current.agent().equals(source.agent())
        && Objects.equals(current.placement(), source.placement())
        && current.delegationPath().equals(source.delegationPath());
  }

  /** Public wire projection preserves entry coordinates, even for private control nodes. */
  public static ObjectNode publicPayload(EntryPayload source) {
    return publicPayload(source, driver -> Set.of());
  }

  /** Public wire projection with Driver-supplied settings whitelists keyed by Driver id. */
  public static ObjectNode publicPayload(
      EntryPayload source, Function<String, Set<String>> publicFields) {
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
    EntryPayload shared = sharedPayload(source, publicFields);
    if (shared == null) {
      return JsonNodeFactory.instance.objectNode();
    }
    return CODEC.encodeNode(shared);
  }

  /**
   * Portable history facts; a null payload denotes an execution-private node, not a message.
   * Settings default to an empty whitelist.
   */
  public static EntryPayload sharedPayload(EntryPayload source) {
    return sharedPayload(source, driver -> Set.of());
  }

  /** Portable history facts with Driver-supplied settings whitelists keyed by Driver id. */
  public static EntryPayload sharedPayload(
      EntryPayload source, Function<String, Set<String>> publicFields) {
    return switch (source) {
      case SystemPayload ignored -> null;
      case NativeCompactionPayload ignored -> null;
      case NativeLaunchPayload launch -> new NativeLaunchPayload(
          null,
          sharedSettings(launch.settings(), publicFields),
          launch.ownerThreadId(),
          sharedMessages(launch.input()));
      case NativeTerminalPayload terminal -> new NativeTerminalPayload(
          null,
          terminal.ownerThreadId(),
          terminal.status(),
          terminal.error() == null ? null : publicError(terminal.error()),
          sharedMessages(terminal.unansweredInput()));
      case RootPayload root -> new RootPayload(sharedSettings(root.settings(), publicFields));
      case SettingsPayload settings -> new SettingsPayload(
          sharedSettings(settings.settings(), publicFields), settings.ownerThreadId());
      case TurnStartPayload start -> new TurnStartPayload(
          start.reason(),
          sharedSettings(start.settings(), publicFields),
          start.ownerThreadId(),
          null);
      case CompactionStartPayload start -> new CompactionStartPayload(
          start.compaction().mode() == CompactionMode.NATIVE
              ? CompactionStart.nativeRequest()
              : CompactionStart.pending(
                  start.compaction().trigger(), start.compaction().cutEntryId()),
          sharedSettings(start.settings(), publicFields),
          start.ownerThreadId(),
          null);
      case CompactionEndPayload ignored -> source;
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

  /**
   * Projects only Driver-whitelisted string or null setting fields; unknown fields stay private.
   */
  public static ExecutionSelection publicSelection(
      ExecutionSelection selection, Set<String> publicFields) {
    Objects.requireNonNull(selection, "selection");
    Objects.requireNonNull(publicFields, "publicFields");
    var source = JsonCodecSupport.readTree(HarnessJson.STRICT_DECIMAL, selection.settingsJson());
    var result = JsonNodeFactory.instance.objectNode();
    for (String field : publicFields.stream().sorted().toList()) {
      var value = source.get(field);
      if (value != null && (value.isString() || value.isNull())) {
        result.set(field, value);
      }
    }
    return new ExecutionSelection(selection.driver(), result.toString());
  }

  public static BranchSettings sharedSettings(
      BranchSettings settings, Function<String, Set<String>> publicFields) {
    Objects.requireNonNull(publicFields, "publicFields");
    ExecutionSelection execution = settings.execution();
    return new BranchSettings(
        settings.agentId(),
        execution == null
            ? null
            : publicSelection(execution, publicFields.apply(execution.driver())));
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

  private static List<AgentMessage> sharedMessages(List<AgentMessage> messages) {
    return messages.stream().map(VisibleHistory::sharedMessage).toList();
  }

  private static MessagePayload sharedMessage(MessagePayload message) {
    ToolResultMetadata tool = message.toolResultMetadata();
    if (tool != null && tool.inputReceipt() != null) {
      tool =
          new ToolResultMetadata(
              tool.invocationId(),
              tool.assistantEntryId(),
              tool.callIndex(),
              tool.status(),
              tool.reason(),
              null);
    }
    return new MessagePayload(sharedMessage(message.message()), message.assistantMetadata(), tool);
  }

  static AgentMessage sharedMessage(AgentMessage message) {
    return new AgentMessage(message.role(), sharedContents(message.contents()));
  }

  private static List<AgentMessageContent> sharedContents(List<AgentMessageContent> source) {
    List<AgentMessageContent> contents = new ArrayList<>();
    boolean removed = false;
    for (AgentMessageContent content : source) {
      switch (content) {
        case AttachmentMessageContent ignored -> removed =
            true; // Only retained Resource references are portable.
        case NativeAssistantBlockContent ignored -> removed = true;
        case RedactedThinkingMessageContent ignored -> removed = true;
        case ThinkingMessageContent ignored -> removed = true;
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
    if (removed
        && (contents.isEmpty()
            || contents.stream()
                .allMatch(
                    content ->
                        content instanceof TextMessageContent text && text.text().isEmpty()))) {
      contents.add(new TextMessageContent("[No shared output]"));
    }
    return contents;
  }
}
