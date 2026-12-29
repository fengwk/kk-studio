package fun.fengwk.kkstudio.harness.api.history;

import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.session.AgentMessageRole;
import fun.fengwk.kkstudio.harness.model.provider.GenerationStopReason;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 一条不可变的 root-to-head Entry 链（Thread head cursor 指向的完整历史路径）。
 *
 * <p>构造时防御性拷贝并校验：非空；同一 Session；ROOT 在前且唯一；parent 链连续（每个非 ROOT Entry 的 parentEntryId 等于前一个 Entry 的
 * id）；ID 不重复。Turn 顺序与 TURN_END outcome 前置条件委托 {@link TurnPathValidator}：ROOT 后所有非 ROOT entry 必须在
 * open TURN_START 内；TURN_END 只能关闭当前 open TURN_START 且 turnStartEntryId 匹配；未关闭 TURN_START 后不得出现第二个
 * TURN_START；input / Assistant result / ToolResult 前缀顺序按 outcome 校验。路径可以在任意 prefix 截断（最后一个 Entry 即
 * head，由调用方按 root-to-head 顺序传入）。不提供泛化 tree / repository API。
 */
public record EntryPath(List<Entry> entries) {

  public EntryPath {
    Objects.requireNonNull(entries, "entries");
    if (entries.isEmpty()) {
      throw new IllegalArgumentException("entry path must not be empty");
    }
    entries = List.copyOf(entries);
    validate(entries);
  }

  private static void validate(List<Entry> entries) {
    UUID sessionId = entries.get(0).sessionId();
    boolean rootSeen = false;
    Set<UUID> ids = new HashSet<>();
    TurnPathValidator turns = new TurnPathValidator();
    for (int i = 0; i < entries.size(); i++) {
      Entry entry = entries.get(i);
      if (!entry.sessionId().equals(sessionId)) {
        throw new IllegalArgumentException("entry path must belong to one session");
      }
      if (!ids.add(entry.id())) {
        throw new IllegalArgumentException("entry path must not contain duplicate entry ids");
      }
      if (entry.payload().type().isRoot()) {
        if (rootSeen) {
          throw new IllegalArgumentException("entry path must contain exactly one ROOT");
        }
        rootSeen = true;
      } else {
        if (i == 0) {
          throw new IllegalArgumentException("entry path must start with ROOT");
        }
        Entry parent = entries.get(i - 1);
        if (!Objects.equals(entry.parentEntryId(), parent.id())) {
          throw new IllegalArgumentException("entry parent chain must be contiguous");
        }
        turns.visit(entry);
      }
    }
  }

  /** 返回 ROOT Entry。 */
  public Entry root() {
    return entries.get(0);
  }

  /** 返回 head Entry（路径最后一个 Entry）。 */
  public Entry head() {
    return entries.get(entries.size() - 1);
  }

  /**
   * 返回跳过尾部控制 Entry（{@link EntryType#isControl()}）后的最近 Entry：它们都可追加在回合之间，判定续写义务等回合锚点必须看到其之前的
   * TURN_END。
   */
  public Entry headIgnoringTrailingControlEntries() {
    for (int i = entries.size() - 1; i >= 0; i--) {
      Entry entry = entries.get(i);
      if (!entry.payload().type().isControl()) {
        return entry;
      }
    }
    return root();
  }

  /** Whether the latest assistant turn is paused for provider continuation. */
  public boolean latestAssistantContinues() {
    for (int index = entries.size() - 1; index >= 0; index--) {
      if (entries.get(index).payload() instanceof MessagePayload message
          && message.message().role() == AgentMessageRole.ASSISTANT
          && message.assistantMetadata() != null) {
        return message.assistantMetadata().stopReason() == GenerationStopReason.CONTINUE;
      }
    }
    return false;
  }

  /** Whether this path starts a new request-context segment after compaction or has no baseline. */
  public boolean requiresSystemBaseline() {
    int baselineIndex = -1;
    int compactionIndex = -1;
    for (int i = 0; i < entries.size(); i++) {
      EntryPayload payload = entries.get(i).payload();
      if (payload instanceof SystemPayload system && system.baseline()) {
        baselineIndex = i;
      } else if (payload instanceof CompactionPayload) {
        compactionIndex = i;
      }
    }
    return baselineIndex < 0 || compactionIndex > baselineIndex;
  }

  /** 返回沿路径归约的请求 system context；尚无 SYSTEM 基线时返回空。 */
  public Optional<SystemContext> systemContext() {
    boolean hasSystem =
        entries.stream().anyMatch(entry -> entry.payload() instanceof SystemPayload);
    return hasSystem ? Optional.of(SystemContext.reduce(entries)) : Optional.empty();
  }

  /** Resolve only a baseline belonging to the requested execution driver. */
  public Optional<SystemContext> systemContext(String driver) {
    for (int index = entries.size() - 1; index >= 0; index--) {
      if (entries.get(index).payload() instanceof SystemPayload system && system.baseline()) {
        for (int next = index + 1; next < entries.size(); next++) {
          if (entries.get(next).payload() instanceof HistoryStartPayload start) {
            String owner = start.identity() == null ? null : start.identity().agent().driverId();
            return driver.equals(owner) ? systemContext() : Optional.empty();
          }
        }
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  /** 返回沿路径最近的非协调 settings snapshot；COMPACTION_START 的 settings 只描述压缩执行模型，不污染真实 branch settings。 */
  public BranchSettings baseSettings() {
    BranchSettings settings = ((RootPayload) root().payload()).settings();
    for (Entry entry : entries) {
      if (entry.payload() instanceof TurnStartPayload start) {
        settings = start.settings();
      } else if (entry.payload() instanceof NativeLaunchPayload launch) {
        settings = launch.settings();
      } else if (entry.payload() instanceof SettingsPayload applied) {
        settings = applied.settings();
      }
    }
    return settings;
  }

  /** 用 {@link TurnPathValidator} 归约当前未关闭 Turn 的事实；没有未关闭 Turn 时返回 {@link Optional#empty()}。 */
  public Optional<OpenTurn> openTurn() {
    TurnPathValidator turns = new TurnPathValidator();
    for (int i = 1; i < entries.size(); i++) {
      turns.visit(entries.get(i));
    }
    return Optional.ofNullable(turns.openTurn());
  }

  /** 返回当前尚未被 TURN_END 关闭的 TURN_START Entry；没有 open Turn 时返回 {@link Optional#empty()}。 */
  public Optional<Entry> openTurnStart() {
    for (int i = entries.size() - 1; i >= 0; i--) {
      Entry entry = entries.get(i);
      if (entry.payload() instanceof TurnStartPayload) {
        return Optional.of(entry);
      }
      if (entry.payload() instanceof TurnEndPayload
          || entry.payload() instanceof NativeLaunchPayload
          || entry.payload() instanceof NativeTerminalPayload) {
        return Optional.empty();
      }
    }
    return Optional.empty();
  }

  /** 返回当前尚未被 COMPACTION_END 关闭的 COMPACTION_START Entry（非 Turn）；没有时返回空。 */
  public Optional<Entry> openCompactionStart() {
    for (int i = entries.size() - 1; i >= 0; i--) {
      Entry entry = entries.get(i);
      if (entry.payload() instanceof CompactionStartPayload) {
        return Optional.of(entry);
      }
      if (entry.payload() instanceof CompactionEndPayload
          || entry.payload() instanceof TurnStartPayload
          || entry.payload() instanceof TurnEndPayload) {
        return Optional.empty();
      }
    }
    return Optional.empty();
  }
}
