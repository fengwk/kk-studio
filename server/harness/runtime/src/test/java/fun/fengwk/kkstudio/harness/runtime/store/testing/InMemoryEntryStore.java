package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.history.CompactionEndPayload;
import fun.fengwk.kkstudio.harness.api.history.CompactionStartPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPathMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntryPathTestMetrics;
import fun.fengwk.kkstudio.harness.api.history.EntrySlice;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NativeLaunchPayload;
import fun.fengwk.kkstudio.harness.api.history.NativeTerminalPayload;
import fun.fengwk.kkstudio.harness.api.history.RootPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnEndPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.spi.store.EntryStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Entry 聚合原语：append-only 不可变历史。
 *
 * <p>写入前用完整 {@link EntryPath} 校验（每 Session 一个 ROOT 且 ROOT 先于其他 Entry、parent 连续且同 Session、createdAt
 * 顺序与 turn / tool-prefix 结构），删除按叶子优先逐层剥离。
 */
final class InMemoryEntryStore implements EntryStore {

  private final InMemoryHarnessTransaction tx;
  private final InMemoryState state;

  InMemoryEntryStore(InMemoryHarnessTransaction tx) {
    this.tx = tx;
    this.state = tx.state();
  }

  @Override
  public void insert(Entry entry) {
    tx.checkOpen();
    Objects.requireNonNull(entry, "entry");
    MillisecondTime.requireMillisecondPrecision(entry.createdAt());
    InMemoryHarnessTransaction.requireAbsent(state.entries, entry.id(), "entry");
    if (!state.sessions.containsKey(entry.sessionId())) {
      throw new IllegalArgumentException("session " + entry.sessionId() + " does not exist");
    }
    boolean root = entry.payload().type().isRoot();
    if (root) {
      if (hasRoot(entry.sessionId())) {
        throw new IllegalArgumentException(
            "session " + entry.sessionId() + " already has a ROOT entry");
      }
      new EntryPath(List.of(entry));
    } else {
      if (!hasRoot(entry.sessionId())) {
        throw new IllegalArgumentException(
            "session " + entry.sessionId() + " must have a ROOT entry before any other entry");
      }
      // 写入前校验 parent path + new entry 的完整 EntryPath（turn / tool-prefix 结构不能以非法序列进入 store）。
      EntryPath parentPath = loadPath(entry.parentEntryId());
      List<Entry> nextPath = new ArrayList<>(parentPath.entries());
      nextPath.add(entry);
      new EntryPath(nextPath);
    }
    append(entry);
  }

  @Override
  public void insertForkEntries(Long rootEntryId, List<Entry> entries) {
    tx.checkOpen();
    List<Entry> candidate = new ArrayList<>(entries.size() + 1);
    candidate.add(loadPath(rootEntryId).head());
    candidate.addAll(entries);
    EntryPath path = new EntryPath(candidate);
    List<Entry> copied = path.entries().subList(1, path.entries().size());
    for (Entry entry : copied) {
      MillisecondTime.requireMillisecondPrecision(entry.createdAt());
      InMemoryHarnessTransaction.requireAbsent(state.entries, entry.id(), "entry");
    }
    copied.forEach(this::append);
  }

  private void append(Entry entry) {
    state.entries.put(entry.id(), entry);
    state.entrySequences.put(entry.id(), ++state.nextEntrySequence);
  }

  private boolean hasRoot(Long sessionId) {
    return findRoot(sessionId).isPresent();
  }

  @Override
  public Optional<Entry> find(Long id) {
    tx.checkOpen();
    return Optional.ofNullable(state.entries.get(id));
  }

  @Override
  public Optional<Entry> findRoot(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    for (Entry entry : state.entries.values()) {
      if (entry.sessionId().equals(sessionId) && entry.payload().type().isRoot()) {
        return Optional.of(entry);
      }
    }
    return Optional.empty();
  }

  @Override
  public EntryPath loadPath(Long headEntryId) {
    tx.checkOpen();
    List<Entry> path = new ArrayList<>();
    Long cursor = headEntryId;
    while (cursor != null) {
      Entry entry = tx.requireExistingEntry(cursor);
      path.add(entry);
      cursor = entry.payload().type().isRoot() ? null : entry.parentEntryId();
    }
    Collections.reverse(path);
    return new EntryPath(path);
  }

  /**
   * 只回溯到当前状态所需锚点：head、非控制 head、open 或被 TURN_END 引用的 TURN_START，以及最近 settings。 不调用 {@link
   * #loadPath(Long)}。
   */
  @Override
  public EntryCurrentState loadCurrent(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    Entry head = tx.requireExistingEntry(headEntryId);
    Entry nonControl = null;
    Entry openTurn = null;
    Entry openCompaction = null;
    boolean compactionResolved = false;
    boolean turnResolved = false;
    BranchSettings settings = null;
    Entry referenced = null;
    boolean referencedResolved = false;
    Long cursor = headEntryId;
    while (cursor != null) {
      Entry entry = tx.requireExistingEntry(cursor);
      if (nonControl == null && !entry.payload().type().isControl()) {
        nonControl = entry;
        referencedResolved = !(entry.payload() instanceof TurnEndPayload);
      }
      if (!turnResolved) {
        if (entry.payload() instanceof TurnStartPayload) {
          openTurn = entry;
          turnResolved = true;
        } else if (entry.payload() instanceof TurnEndPayload) {
          turnResolved = true;
        }
      }
      if (!compactionResolved) {
        if (entry.payload() instanceof CompactionStartPayload) {
          openCompaction = entry;
          compactionResolved = true;
        } else if (entry.payload() instanceof CompactionEndPayload) {
          compactionResolved = true;
        }
      }
      if (settings == null) {
        settings = settingsOf(entry);
      }
      if (nonControl != null
          && !referencedResolved
          && nonControl.payload() instanceof TurnEndPayload end
          && entry.id().equals(end.turnStartEntryId())
          && entry.payload() instanceof TurnStartPayload) {
        referenced = entry;
        referencedResolved = true;
      }
      if (nonControl != null
          && turnResolved
          && compactionResolved
          && settings != null
          && referencedResolved) {
        break;
      }
      cursor = entry.payload().type().isRoot() ? null : entry.parentEntryId();
    }
    if (nonControl == null || settings == null || !referencedResolved) {
      throw new IllegalArgumentException("entry path for " + headEntryId + " is incomplete");
    }
    Entry referencedCompaction =
        nonControl.payload() instanceof CompactionEndPayload end
            ? tx.requireExistingEntry(end.compactionStartEntryId())
            : null;
    return new EntryCurrentState(
        head, nonControl, openTurn, referenced, openCompaction, referencedCompaction, settings);
  }

  /** 收集祖先 Entry 引用后交给参考算法，不构造 {@link EntryPath}，也不复制计数规则。 */
  @Override
  public EntryPathMetrics loadPathMetrics(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    List<Entry> ancestors = new ArrayList<>();
    Long cursor = headEntryId;
    while (cursor != null) {
      Entry entry = tx.requireExistingEntry(cursor);
      ancestors.add(entry);
      cursor = entry.payload().type().isRoot() ? null : entry.parentEntryId();
    }
    Collections.reverse(ancestors);
    return EntryPathTestMetrics.from(ancestors);
  }

  /** 命中 candidate 即停止；未知或其它分支为 false，缺失 head 沿完整路径读取拒绝。 */
  @Override
  public boolean isAncestor(Long headEntryId, Long candidateEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    Objects.requireNonNull(candidateEntryId, "candidateEntryId");
    tx.requireExistingEntry(headEntryId);
    if (state.entries.get(candidateEntryId) == null) {
      return false;
    }
    Long cursor = headEntryId;
    while (cursor != null) {
      Entry entry = tx.requireExistingEntry(cursor);
      if (entry.id().equals(candidateEntryId)) {
        return true;
      }
      cursor = entry.payload().type().isRoot() ? null : entry.parentEntryId();
    }
    return false;
  }

  private static BranchSettings settingsOf(Entry entry) {
    if (entry.payload() instanceof TurnStartPayload start) {
      return start.settings();
    }
    if (entry.payload() instanceof SettingsPayload applied) {
      return applied.settings();
    }
    if (entry.payload() instanceof RootPayload root) {
      return root.settings();
    }
    return null;
  }

  /** 内存增量读取与 PostgreSQL 同语义：从 head 回溯，命中祖先即停且不含游标；非祖先、另一 Session 或未知游标回到完整链。 */
  @Override
  public EntrySlice loadSlice(Long headEntryId, Long afterEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    if (afterEntryId == null) {
      return new EntrySlice(null, loadPath(headEntryId).entries());
    }
    List<Entry> suffix = new ArrayList<>();
    Long cursor = headEntryId;
    while (cursor != null) {
      Entry entry = tx.requireExistingEntry(cursor);
      if (entry.id().equals(afterEntryId)) {
        Collections.reverse(suffix);
        return new EntrySlice(afterEntryId, suffix);
      }
      suffix.add(entry);
      cursor = entry.payload().type().isRoot() ? null : entry.parentEntryId();
    }
    Collections.reverse(suffix);
    return new EntrySlice(null, suffix);
  }

  @Override
  public BranchSettings loadBranchSettings(Long headEntryId) {
    tx.checkOpen();
    Objects.requireNonNull(headEntryId, "headEntryId");
    // 参考实现直接复用完整路径语义：与 PostgreSQL 窄查询保持同一 settings 结果。
    return loadPath(headEntryId).baseSettings();
  }

  @Override
  public List<Entry> loadPageBySession(Long sessionId, Long afterEntryId, int limit) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    if (!state.sessions.containsKey(sessionId)) {
      throw new IllegalArgumentException("session " + sessionId + " does not exist");
    }
    long afterSequence = -1L;
    if (afterEntryId != null) {
      Entry cursor = state.entries.get(afterEntryId);
      Long sequence = state.entrySequences.get(afterEntryId);
      if (cursor == null || sequence == null || !cursor.sessionId().equals(sessionId)) {
        throw new IllegalArgumentException(
            "cursor entry " + afterEntryId + " does not belong to session " + sessionId);
      }
      afterSequence = sequence;
    }
    List<Entry> entries = new ArrayList<>();
    for (Entry entry : sessionEntriesInCreationOrder(sessionId)) {
      if (sequenceOf(entry.id()) > afterSequence) {
        entries.add(entry);
      }
    }
    return List.copyOf(entries.size() > limit ? entries.subList(0, limit) : entries);
  }

  /** 与 PostgreSQL {@code order by sequence} 一致：只按写入先后，不按时间戳或 Long 推断。 */
  private List<Entry> sessionEntriesInCreationOrder(Long sessionId) {
    List<Entry> entries = new ArrayList<>();
    for (Entry entry : state.entries.values()) {
      if (entry.sessionId().equals(sessionId)) {
        entries.add(entry);
      }
    }
    entries.sort(Comparator.comparingLong(entry -> sequenceOf(entry.id())));
    return List.copyOf(entries);
  }

  private long sequenceOf(Long entryId) {
    Long sequence = state.entrySequences.get(entryId);
    if (sequence == null) {
      throw new IllegalStateException("entry " + entryId + " has no append sequence");
    }
    return sequence;
  }

  @Override
  public Optional<Entry> findToolResultByInvocationId(Long sessionId, Long invocationId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    Objects.requireNonNull(invocationId, "invocationId");
    Entry found = null;
    for (Entry entry : state.entries.values()) {
      if (!entry.sessionId().equals(sessionId)
          || !(entry.payload() instanceof MessagePayload message)
          || message.toolResultMetadata() == null
          || !invocationId.equals(message.toolResultMetadata().invocationId())) {
        continue;
      }
      if (found != null) {
        throw new IllegalStateException(
            "multiple tool result entries reference invocation " + invocationId);
      }
      found = entry;
    }
    return Optional.ofNullable(found);
  }

  @Override
  public void pruneBranchHistory(Long sessionId, List<Long> deletedThreadIds) {
    var kept = new HashSet<Long>();
    for (var thread : tx.threads().listBySession(sessionId)) {
      for (var entry : loadPath(thread.headEntryId()).entries()) {
        kept.add(entry.id());
      }
    }
    for (var entry : sessionEntriesInCreationOrder(sessionId)) {
      if (!kept.contains(entry.id())) {
        state.entries.remove(entry.id());
        state.entrySequences.remove(entry.id());
      } else if (entry.payload() instanceof IdentityPayload owner
          && owner.identity() != null
          && deletedThreadIds.contains(owner.ownerThreadId())) {
        var history =
            switch (entry.payload()) {
              case TurnStartPayload p -> new TurnStartPayload(
                  p.reason(), p.settings(), p.ownerThreadId());
              case CompactionStartPayload p -> new CompactionStartPayload(
                  p.compaction(), p.settings(), p.ownerThreadId(), null);
              case NativeLaunchPayload p -> new NativeLaunchPayload(
                  null, p.settings(), p.ownerThreadId(), p.input());
              case NativeTerminalPayload p -> new NativeTerminalPayload(
                  null, p.ownerThreadId(), p.status(), p.error(), p.unansweredInput());
              default -> throw new IllegalStateException("Unknown identity payload");
            };
        state.entries.put(
            entry.id(),
            new Entry(entry.id(), sessionId, entry.parentEntryId(), history, entry.createdAt()));
      }
    }
  }

  @Override
  public int delete(Long sessionId) {
    tx.checkOpen();
    Objects.requireNonNull(sessionId, "sessionId");
    int before = state.entries.size();
    state
        .entries
        .values()
        .removeIf(
            entry -> {
              if (!entry.sessionId().equals(sessionId)) {
                return false;
              }
              state.entrySequences.remove(entry.id());
              return true;
            });
    return before - state.entries.size();
  }
}
