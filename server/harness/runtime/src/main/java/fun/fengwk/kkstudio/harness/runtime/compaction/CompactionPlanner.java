package fun.fengwk.kkstudio.harness.runtime.compaction;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionConfig;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionTrigger;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.AssistantAbortedPayload;
import fun.fengwk.kkstudio.harness.api.history.AssistantErrorPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.ModelAttemptFailurePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.session.AgentMessage;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryBodyMessages;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Selects the compaction cut for a compaction branch: a closed-turn boundary that leaves the newest
 * model-call turn in the main thread and never precedes the latest complete compaction end.
 */
public final class CompactionPlanner {

  private final CompactionConfig config;

  public CompactionPlanner(CompactionConfig config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  /** Returns empty when the path contains no complete prefix that can be summarized. */
  public Optional<CompactionPreparation> prepare(
      EntryPath path, CompactionTrigger trigger, long contextWindow) {
    Objects.requireNonNull(trigger, "trigger");
    return planCut(path, contextWindow).map(cut -> new CompactionPreparation(trigger, cut));
  }

  /**
   * Returns the oldest usable cut boundary required by both the keep-recent limit and the latest
   * model call.
   */
  private Optional<UUID> planCut(EntryPath path, long contextWindow) {
    Objects.requireNonNull(path, "path");
    if (contextWindow <= 0) {
      throw new IllegalArgumentException("contextWindow must be positive");
    }
    List<Entry> entries = path.entries();
    if (path.openTurnStart().isPresent() || path.openCompactionStart().isPresent()) {
      throw new IllegalArgumentException("compaction cut planning requires a closed boundary path");
    }

    Compactions.CompactionSpan prior = priorCompaction(path, entries);
    int priorSummaryCutIndex =
        prior == null ? 0 : indexOfId(entries, prior.freezing().cutEntryId());
    int minNewCutIndex = prior == null ? -1 : prior.endIndex();
    List<Turn> turns = closedBoundaries(path, entries, priorSummaryCutIndex);
    boolean[] visible = TokenEstimator.visibilityMask(entries);
    int latestCall = latestModelCallTurn(turns);
    if (latestCall < 0) {
      return Optional.empty();
    }

    int latestBoundaryIndex =
        latestCall == 0 ? priorSummaryCutIndex : turns.get(latestCall - 1).endIndex();
    if (latestBoundaryIndex < minNewCutIndex) {
      return Optional.empty();
    }
    int keepBoundaryIndex =
        keepRecentBoundary(
            entries, visible, turns, priorSummaryCutIndex, config.effectiveKeep(contextWindow));
    int rawBoundaryIndex = Math.min(latestBoundaryIndex, keepBoundaryIndex);
    if (rawBoundaryIndex <= priorSummaryCutIndex) {
      return Optional.empty();
    }
    int boundaryIndex = Math.max(rawBoundaryIndex, minNewCutIndex);
    if (!hasSummarizableConversation(entries, visible, priorSummaryCutIndex, boundaryIndex)) {
      return Optional.empty();
    }
    return Optional.of(entries.get(boundaryIndex).id());
  }

  private static Compactions.CompactionSpan priorCompaction(EntryPath path, List<Entry> entries) {
    return Compactions.latestComplete(path)
        .map(
            span -> {
              int summaryCutIndex = indexOfId(entries, span.freezing().cutEntryId());
              if (summaryCutIndex < 0
                  || summaryCutIndex >= span.startIndex()
                  || !(entries.get(summaryCutIndex).payload() instanceof TurnEndPayload
                      || entries.get(summaryCutIndex).payload() instanceof CompactionEndPayload)) {
                throw new IllegalStateException(
                    "complete compaction cut is not on the current path");
              }
              return span;
            })
        .orElse(null);
  }

  /** 可切分的闭合边界：真实模型闭合回合，或闭合的 SUMMARY 压缩区间（其 COMPACTION_END 可作后续压缩 cut）。 */
  private static List<Turn> closedBoundaries(EntryPath path, List<Entry> entries, int afterIndex) {
    List<Turn> boundaries = new ArrayList<>();
    List<Compactions.CompactionSpan> spans = Compactions.scan(path);
    for (int end = afterIndex + 1; end < entries.size(); end++) {
      if (entries.get(end).payload() instanceof CompactionEndPayload) {
        for (Compactions.CompactionSpan span : spans) {
          if (span.endIndex() == end
              && span.freezing().mode() != CompactionMode.NATIVE
              && span.startIndex() > afterIndex) {
            boundaries.add(new Turn(span.startIndex(), end, null, false));
          }
        }
        continue;
      }
      if (!(entries.get(end).payload() instanceof TurnEndPayload)) {
        continue;
      }
      int startIndex = CompactionHistory.closedTurnStartIndex(entries, end);
      if (startIndex <= afterIndex) {
        continue;
      }
      TurnStartPayload start = (TurnStartPayload) entries.get(startIndex).payload();
      boolean modelCall = false;
      for (int i = startIndex + 1; i < end; i++) {
        Entry entry = entries.get(i);
        modelCall |=
            entry.payload() instanceof ModelAttemptFailurePayload
                || entry.payload() instanceof AssistantAbortedPayload
                || entry.payload() instanceof AssistantErrorPayload
                || (entry.payload() instanceof MessagePayload message
                    && message.message().role() == AgentMessageRole.ASSISTANT);
      }
      boundaries.add(new Turn(startIndex, end, start.reason(), modelCall));
    }
    return boundaries;
  }

  private static int latestModelCallTurn(List<Turn> turns) {
    for (int turnIndex = turns.size() - 1; turnIndex >= 0; turnIndex--) {
      Turn turn = turns.get(turnIndex);
      if (!turn.modelCall()
          || turn.reason() == null
          || (turn.reason() != TurnStartReason.INPUT
              && turn.reason() != TurnStartReason.CONTINUATION)) {
        continue;
      }
      return turnIndex;
    }
    return -1;
  }

  private static int keepRecentBoundary(
      List<Entry> entries,
      boolean[] visible,
      List<Turn> turns,
      int lowerBoundIndex,
      long keepTokens) {
    long accumulated = 0L;
    for (int turnIndex = turns.size() - 1; turnIndex >= 0; turnIndex--) {
      Turn turn = turns.get(turnIndex);
      for (int i = turn.startIndex(); i <= turn.endIndex(); i++) {
        if (visible[i]) {
          accumulated = Math.addExact(accumulated, TokenEstimator.estimateTokens(entries.get(i)));
          for (AgentMessage body : HistoryBodyMessages.bodyMessages(entries, i)) {
            accumulated = Math.addExact(accumulated, TokenEstimator.contentTokens(body.contents()));
          }
        }
      }
      if (accumulated > keepTokens) {
        return turnIndex == 0 ? lowerBoundIndex : turns.get(turnIndex - 1).endIndex();
      }
    }
    return lowerBoundIndex;
  }

  private static boolean hasSummarizableConversation(
      List<Entry> entries, boolean[] visible, int afterIndex, int upToIndex) {
    for (int i = afterIndex + 1; i <= upToIndex; i++) {
      if (visible[i] && isSummarizableConversationEntry(entries, i)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isSummarizableConversationEntry(List<Entry> entries, int index) {
    Entry entry = entries.get(index);
    return !HistoryBodyMessages.bodyMessages(entries, index).isEmpty()
        || entry.payload() instanceof MessagePayload
        || entry.payload() instanceof CustomMessagePayload
        || entry.payload() instanceof NotificationPayload
        || entry.payload() instanceof AssistantAbortedPayload;
  }

  private static int indexOfId(List<Entry> entries, UUID id) {
    for (int i = 0; i < entries.size(); i++) {
      if (entries.get(i).id().equals(id)) {
        return i;
      }
    }
    return -1;
  }

  private record Turn(int startIndex, int endIndex, TurnStartReason reason, boolean modelCall) {}
}
