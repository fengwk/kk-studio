package fun.fengwk.kkstudio.harness.runtime;

import fun.fengwk.kkstudio.harness.api.compaction.CompactionMode;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionStart;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.ToolResultMetadata;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.runtime.compaction.CompactionHistory;
import fun.fengwk.kkstudio.harness.runtime.compaction.Compactions;
import fun.fengwk.kkstudio.harness.runtime.history.VisibleHistory;
import fun.fengwk.kkstudio.harness.spi.store.HarnessStore;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * 会话 fork 的有效上下文复制：把来源 branch 在切点处的模型可见上下文复制为新身份的不可变 Entry。
 *
 * <p>复制范围是「切点处的有效上下文」：存在 complete 摘要压缩时从其 {@code cutEntryId} 所在的完整模型 Turn 起（摘要由复制过去的
 * COMPACTION_START/COMPACTION/COMPACTION_END 区间在投影时重建），否则从 ROOT 之后的完整历史起；两者都以切点（ROOT 或已闭合
 * TURN_END）收尾。因此复制的模型 Turn 与压缩协调区间都完整，绝不修补半轮或伪造切点。
 *
 * <p>只复制共享历史事实：重写跨 Entry 的引用（压缩 cut / compactionStartEntryId 与 tool result 的 assistantEntryId）到新
 * id，绝不复用旧身份；NATIVE 压缩区间与 Local 原始注入不进入 Fork。invocation / command / join 与执行控制绝不复制。
 */
final class SessionForkCopy {

  private SessionForkCopy() {}

  /**
   * 把 {@code sourceCutPath}（ROOT 到切点）的有效上下文复制到 {@code newSessionId}，父链挂在 {@code newRootEntryId}
   * 之后；按父链顺序返回复制的 Entry，内容为空时返回空列表。
   */
  static List<Entry> copyEffectiveContext(
      HarnessStore.Transaction tx,
      UUID newSessionId,
      UUID newRootEntryId,
      EntryPath sourceCutPath,
      Instant now,
      Function<String, Set<String>> publicFields) {
    List<Entry> entries = sourceCutPath.entries();
    boolean[] included = effectiveEntries(sourceCutPath);
    Map<UUID, UUID> newIds = new HashMap<>();
    UUID parentId = newRootEntryId;
    List<Entry> copiedEntries = new ArrayList<>();
    for (int i = 1; i < entries.size(); i++) {
      if (!included[i]) {
        continue;
      }
      Entry source = entries.get(i);
      EntryPayload shared = VisibleHistory.sharedPayload(source.payload(), publicFields);
      if (shared == null) {
        continue;
      }
      UUID newId = tx.nextId();
      newIds.put(source.id(), newId);
      Entry copied =
          new Entry(newId, newSessionId, parentId, remapPayload(tx, shared, newIds), now);
      parentId = newId;
      copiedEntries.add(copied);
    }
    tx.entries().insertForkEntries(newRootEntryId, copiedEntries);
    return List.copyOf(copiedEntries);
  }

  /** 逆序保留最新切点及其后缀；闭合压缩区间作为非 Turn 单元整体取舍，NATIVE 区间不复制。 */
  private static boolean[] effectiveEntries(EntryPath path) {
    List<Entry> entries = path.entries();
    boolean[] included = new boolean[entries.size()];
    UUID latestCut =
        Compactions.latestComplete(path).map(span -> span.freezing().cutEntryId()).orElse(null);
    Set<UUID> requiredCuts = new HashSet<>();
    boolean suffix = true;
    for (int i = entries.size() - 1; i > 0; i--) {
      Entry entry = entries.get(i);
      EntryPayload payload = entry.payload();
      if (payload instanceof CompactionEndPayload) {
        int startIndex = compactionStartIndex(entries, i);
        CompactionStartPayload start = (CompactionStartPayload) entries.get(startIndex).payload();
        if (start.compaction().mode() != CompactionMode.NATIVE
            && (requiredCuts.remove(entry.id()) || suffix)) {
          Arrays.fill(
              included, extendBackOverBetweenTurnControls(entries, startIndex), i + 1, true);
          requiredCuts.add(start.compaction().cutEntryId());
        }
        if (entry.id().equals(latestCut)) {
          suffix = false;
        }
        i = startIndex;
        continue;
      }
      if (payload instanceof TurnEndPayload) {
        int startIndex = CompactionHistory.closedTurnStartIndex(entries, i);
        if (requiredCuts.remove(entry.id()) || suffix) {
          Arrays.fill(
              included, extendBackOverBetweenTurnControls(entries, startIndex), i + 1, true);
        }
        if (entry.id().equals(latestCut)) {
          suffix = false;
        }
        i = startIndex;
        continue;
      }
      included[i] |= suffix;
    }
    if (!requiredCuts.isEmpty()) {
      throw new IllegalStateException("fork compaction cut must reference a prior shared TURN_END");
    }
    return included;
  }

  private static int compactionStartIndex(List<Entry> entries, int endIndex) {
    CompactionEndPayload end = (CompactionEndPayload) entries.get(endIndex).payload();
    for (int i = endIndex - 1; i > 0; i--) {
      if (entries.get(i).payload() instanceof CompactionStartPayload
          && entries.get(i).id().equals(end.compactionStartEntryId())) {
        return i;
      }
    }
    throw new IllegalStateException("missing COMPACTION_START for COMPACTION_END");
  }

  /** 从 {@code index} 向前吸收紧邻的回合间通知 / SETTINGS；绝不越过 ROOT。 */
  private static int extendBackOverBetweenTurnControls(List<Entry> entries, int index) {
    int start = index;
    while (start > 1 && isBetweenTurnControl(entries.get(start - 1).payload())) {
      start--;
    }
    return start;
  }

  private static boolean isBetweenTurnControl(EntryPayload payload) {
    return payload instanceof NotificationPayload || payload instanceof SettingsPayload;
  }

  /** 重写跨 Entry 引用到复制后的新身份；其它 payload 原样保留为历史事实。 */
  private static EntryPayload remapPayload(
      HarnessStore.Transaction tx, EntryPayload payload, Map<UUID, UUID> newIds) {
    if (payload instanceof TurnEndPayload end) {
      return new TurnEndPayload(
          requireMapped(end.turnStartEntryId(), newIds),
          end.outcome(),
          end.continueModel(),
          end.reason());
    }
    if (payload instanceof CompactionEndPayload end) {
      return new CompactionEndPayload(
          requireMapped(end.compactionStartEntryId(), newIds),
          end.outcome(),
          end.continueModel(),
          end.reason());
    }
    if (payload instanceof CompactionStartPayload start) {
      return new CompactionStartPayload(
          CompactionStart.pending(
              start.compaction().trigger(), requireMapped(start.compaction().cutEntryId(), newIds)),
          start.settings(),
          start.ownerThreadId(),
          null);
    }
    if (payload instanceof MessagePayload message) {
      ToolResultMetadata metadata = message.toolResultMetadata();
      ToolResultMetadata copiedMetadata =
          metadata == null
              ? null
              : new ToolResultMetadata(
                  metadata.synthetic() ? null : tx.nextId(),
                  requireMapped(metadata.assistantEntryId(), newIds),
                  metadata.callIndex(),
                  metadata.status(),
                  metadata.reason(),
                  metadata.inputReceipt());
      return new MessagePayload(message.message(), message.assistantMetadata(), copiedMetadata);
    }
    return payload;
  }

  private static UUID requireMapped(UUID sourceId, Map<UUID, UUID> newIds) {
    UUID mapped = newIds.get(sourceId);
    if (mapped == null) {
      throw new IllegalStateException(
          "fork copy references entry " + sourceId + " outside the copied effective context");
    }
    return mapped;
  }
}
