package fun.fengwk.kkstudio.harness.runtime.processor;

import fun.fengwk.kkstudio.harness.api.TurnIdentity;
import fun.fengwk.kkstudio.harness.api.command.CustomMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.SetExecutionCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.compaction.CompactionPreparation;
import fun.fengwk.kkstudio.harness.api.entry.BranchSettings;
import fun.fengwk.kkstudio.harness.api.entry.TurnStartReason;
import fun.fengwk.kkstudio.harness.api.history.CustomMessagePayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.EntryCurrentState;
import fun.fengwk.kkstudio.harness.api.history.EntryPath;
import fun.fengwk.kkstudio.harness.api.history.EntryPayload;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.runtime.history.HistoryNormalization;
import fun.fengwk.kkstudio.harness.runtime.thread.command.CommandHarvestReducer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 纯 turn planner：基于同一事务内捕获的 source EntryPath 与 queued Command 快照构造完整合法 candidate EntryPath，不接触
 * Store、不写任何 durable 状态。Thread YOLO 不进入 plan。
 *
 * <p>INPUT 收获快照内<b>全部</b> queued Command，消费到冻结 cutoff 为止；SET_* 按 sequence 归约成该轮配置， USER_MESSAGE /
 * CUSTOM_MESSAGE 追加对应消息，NOTIFICATION 追加为系统通知 Entry。cutoff 之后到达的输入留到下一轮。
 * 只要快照含至少一条消息或通知就允许规划；纯设置不单独触发。CONTINUATION 只消费设置，保留消息与通知留待下一轮 INPUT；COMPACTION 消费零
 * Command。candidate Entry 使用调用方提供的 ID 分配器，createdAt 使用调用方时钟。
 */
final class TurnPlanBuilder {

  private final CommandHarvestReducer harvestReducer = new CommandHarvestReducer();

  TurnPlan build(
      UUID threadId,
      EntryPath sourcePath,
      TurnStartReason reason,
      List<ThreadCommand> plannedCommands,
      long cutoffSequence,
      Supplier<UUID> idAllocator,
      Instant now,
      CompactionPreparation preparation,
      boolean pendingNotificationInput) {
    return build(
        threadId,
        sourcePath,
        reason,
        plannedCommands,
        cutoffSequence,
        idAllocator,
        now,
        preparation,
        pendingNotificationInput,
        List.of(),
        null);
  }

  TurnPlan build(
      UUID threadId,
      EntryPath sourcePath,
      TurnStartReason reason,
      List<ThreadCommand> plannedCommands,
      long cutoffSequence,
      Supplier<UUID> idAllocator,
      Instant now,
      CompactionPreparation preparation,
      boolean pendingNotificationInput,
      List<ThreadCommand> pendingAppliedNotifications,
      TurnIdentity inheritedIdentity) {
    Objects.requireNonNull(sourcePath, "sourcePath");
    Objects.requireNonNull(reason, "reason");
    Objects.requireNonNull(plannedCommands, "plannedCommands");
    Objects.requireNonNull(pendingAppliedNotifications, "pendingAppliedNotifications");
    Objects.requireNonNull(idAllocator, "idAllocator");
    Objects.requireNonNull(now, "now");
    Objects.requireNonNull(threadId, "threadId");
    if (cutoffSequence < 0) {
      throw new IllegalArgumentException("cutoffSequence must not be negative");
    }
    if ((reason == TurnStartReason.COMPACTION) != (preparation != null)) {
      throw new IllegalArgumentException(
          "compaction preparation must be present iff reason is COMPACTION");
    }
    if (reason == TurnStartReason.STOP) {
      // STOP Turn 只由 StopControl 在自己的事务里完整写入；它绝不调度模型，因此必须 fail closed。
      throw new IllegalArgumentException("STOP turns are never planned by the processor");
    }

    List<ThreadCommand> consumedCommands =
        consumedCommands(reason, plannedCommands, pendingNotificationInput);
    TurnIdentity identity =
        inheritedIdentity != null
            ? inheritedIdentity
            : identityForTurn(sourcePath, reason, consumedCommands, pendingAppliedNotifications);
    if (reason == TurnStartReason.INPUT && consumedCommands.size() < plannedCommands.size()) {
      cutoffSequence = plannedCommands.get(consumedCommands.size()).sequence() - 1;
    }
    BranchSettings settings =
        identity != null
            ? identity.agent().settings()
            : harvestReducer.reduce(threadId, sourcePath.baseSettings(), consumedCommands);
    UUID sessionId = sourcePath.root().sessionId();
    CandidateEntries candidates =
        new CandidateEntries(sessionId, sourcePath.head().id(), idAllocator, now);
    UUID turnStartEntryId =
        appendTurnStart(candidates, sourcePath, reason, settings, threadId, preparation, identity);
    Map<Long, UUID> appliedEntryIds =
        appendConsumedCommands(candidates, reason, consumedCommands, turnStartEntryId);
    return new TurnPlan(
        threadId,
        sessionId,
        cutoffSequence,
        plannedCommands,
        consumedCommands,
        appliedEntryIds,
        candidates.entries(),
        candidates.extend(sourcePath),
        turnStartEntryId,
        candidates.parentId(),
        reason,
        preparation);
  }

  /** 按 reason 过滤出本轮消费的 Command，并拒绝没有任何消息/通知的 INPUT 规划。 */
  private static List<ThreadCommand> consumedCommands(
      TurnStartReason reason,
      List<ThreadCommand> plannedCommands,
      boolean pendingNotificationInput) {
    List<ThreadCommand> consumedCommands = new ArrayList<>();
    UserMessageCommandPayload firstExplicitInput = null;
    TurnIdentity notificationDispatch = null;
    for (ThreadCommand command : plannedCommands) {
      if (reason == TurnStartReason.INPUT
          && command.payload() instanceof UserMessageCommandPayload message
          && message.identity() != null) {
        if (notificationDispatch != null
            || (firstExplicitInput != null
                && (firstExplicitInput.appendToTurnId() == null
                    || !firstExplicitInput.appendToTurnId().equals(message.appendToTurnId())))) {
          break;
        }
        firstExplicitInput = message;
      } else if (reason == TurnStartReason.INPUT
          && firstExplicitInput == null
          && command.payload() instanceof NotificationCommandPayload notification
          && notification.dispatchIdentity() != null) {
        var dispatch = notification.dispatchIdentity();
        if (notificationDispatch != null
            && !notificationDispatch.turnId().equals(dispatch.turnId())) {
          break;
        }
        notificationDispatch = dispatch;
      }
      if (isConsumed(reason, command)) {
        consumedCommands.add(command);
      }
    }
    if ((reason == TurnStartReason.INPUT || reason == TurnStartReason.COMPACTION_BRANCH_INPUT)
        && !hasInputDemand(consumedCommands)
        && !pendingNotificationInput) {
      throw new IllegalArgumentException(
          "INPUT plan requires at least one queued message or notification");
    }
    return consumedCommands;
  }

  private static TurnIdentity identityForTurn(
      EntryPath sourcePath,
      TurnStartReason reason,
      List<ThreadCommand> consumedCommands,
      List<ThreadCommand> pendingAppliedNotifications) {
    if (reason == TurnStartReason.INPUT) {
      List<ThreadCommand> inputs = new ArrayList<>(consumedCommands);
      inputs.addAll(pendingAppliedNotifications);
      inputs.sort((left, right) -> Long.compare(left.sequence(), right.sequence()));
      for (ThreadCommand command : inputs) {
        if (command.payload() instanceof UserMessageCommandPayload message
            && message.identity() != null) {
          return message.identity();
        }
        if (command.payload() instanceof NotificationCommandPayload notification
            && notification.dispatchIdentity() != null) {
          return notificationIdentity(sourcePath, notification);
        }
      }
    } else if (reason == TurnStartReason.CONTINUATION
        || reason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION) {
      Entry previous = EntryCurrentState.from(sourcePath).referencedTurnStartEntry();
      if (previous != null && previous.payload() instanceof TurnStartPayload start) {
        return start.identity();
      }
    }
    if (reason == TurnStartReason.COMPACTION_BRANCH_INPUT) {
      for (ThreadCommand command : consumedCommands) {
        if (command.payload() instanceof CustomMessageCommandPayload message) {
          return message.identity();
        }
      }
    }
    return null;
  }

  private static TurnIdentity notificationIdentity(
      EntryPath sourcePath, NotificationCommandPayload notification) {
    var dispatch = notification.dispatchIdentity();
    return new TurnIdentity(
        notification.notificationId(),
        dispatch.actorId(),
        dispatch.agent(),
        dispatch.placement(),
        dispatch.authorizationSource(),
        sourcePath.head().id(),
        dispatch.authorizationEpoch());
  }

  /** INPUT 先追加历史规范化 suffix，再追加挂在 suffix 末尾的 TURN_START。 */
  private static UUID appendTurnStart(
      CandidateEntries candidates,
      EntryPath sourcePath,
      TurnStartReason reason,
      BranchSettings settings,
      UUID threadId,
      CompactionPreparation preparation,
      TurnIdentity identity) {
    if (reason == TurnStartReason.INPUT) {
      candidates.appendNormalization(sourcePath);
    }
    if (identity != null) {
      return candidates.append(
          TurnStartPayload.execution(
              reason,
              settings,
              threadId,
              preparation == null ? null : preparation.pendingStart(),
              identity));
    }
    return candidates.append(
        new TurnStartPayload(
            reason,
            settings,
            threadId,
            null,
            null,
            preparation == null ? null : preparation.pendingStart(),
            null,
            null,
            null));
  }

  /** 消息与通知按 consumed 顺序追加并记录 applied Entry；设置类命令的 applied 坐标回落到 TURN_START。 */
  private static Map<Long, UUID> appendConsumedCommands(
      CandidateEntries candidates,
      TurnStartReason reason,
      List<ThreadCommand> consumedCommands,
      UUID turnStartEntryId) {
    Map<Long, UUID> appliedEntryIds = new LinkedHashMap<>();
    if (carriesMessages(reason)) {
      for (ThreadCommand command : consumedCommands) {
        switch (command.payload()) {
          case UserMessageCommandPayload value -> candidates.append(
              new MessagePayload(value.message(), null, null));
          case CustomMessageCommandPayload value -> candidates.append(
              new CustomMessagePayload(
                  CustomMessagePayload.CORE_CONTRIBUTOR_ID,
                  CustomMessagePayload.CORE_CUSTOM_TYPE,
                  CustomMessagePayload.CORE_RENDERER_KEY,
                  value.message(),
                  CustomMessagePayload.CORE_DETAILS_JSON));
          case NotificationCommandPayload value -> appliedEntryIds.put(
              command.sequence(),
              candidates.append(
                  new NotificationPayload(
                      value.notificationId(),
                      value.kind(),
                      value.sourceThreadId(),
                      value.message(),
                      value.job())));
          case SetExecutionCommandPayload ignored -> {}
        }
      }
    }
    for (ThreadCommand command : consumedCommands) {
      appliedEntryIds.putIfAbsent(command.sequence(), turnStartEntryId);
    }
    return appliedEntryIds;
  }

  /** 只有这些 reason 会把消息/通知物化进 candidate。 */
  private static boolean carriesMessages(TurnStartReason reason) {
    return reason == TurnStartReason.INPUT
        || reason == TurnStartReason.CONTINUATION
        || reason == TurnStartReason.COMPACTION_BRANCH_INPUT
        || reason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION;
  }

  /** candidate Entry 的追加器：统一分配 ID、维护 parent 链，追加顺序即 candidate 顺序。 */
  private static final class CandidateEntries {

    private final UUID sessionId;
    private final Supplier<UUID> idAllocator;
    private final Instant now;
    private final List<Entry> entries = new ArrayList<>();
    private UUID parentId;

    CandidateEntries(UUID sessionId, UUID parentId, Supplier<UUID> idAllocator, Instant now) {
      this.sessionId = sessionId;
      this.parentId = parentId;
      this.idAllocator = idAllocator;
      this.now = now;
    }

    UUID append(EntryPayload payload) {
      UUID entryId = idAllocator.get();
      entries.add(new Entry(entryId, sessionId, parentId, payload, now));
      parentId = entryId;
      return entryId;
    }

    void appendNormalization(EntryPath sourcePath) {
      for (Entry entry : HistoryNormalization.suffix(sourcePath, idAllocator, now)) {
        entries.add(entry);
        parentId = entry.id();
      }
    }

    List<Entry> entries() {
      return entries;
    }

    UUID parentId() {
      return parentId;
    }

    EntryPath extend(EntryPath sourcePath) {
      List<Entry> fullPath = new ArrayList<>(sourcePath.entries());
      fullPath.addAll(entries);
      return new EntryPath(fullPath);
    }
  }

  /** INPUT 消费全部 queued 快照；CONTINUATION 只消费设置；COMPACTION 消费零 Command。 */
  static boolean isConsumed(TurnStartReason reason, ThreadCommand command) {
    if (reason == TurnStartReason.INPUT) {
      return true;
    }
    if (reason == TurnStartReason.COMPACTION_BRANCH_INPUT) {
      return command.type() == ThreadCommandType.CUSTOM_MESSAGE;
    }
    if (reason == TurnStartReason.COMPACTION
        || reason == TurnStartReason.COMPACTION_BRANCH_CONTINUATION) {
      return false;
    }
    return command.type().isSetting();
  }

  /** INPUT 快照是否含至少一条消息或系统通知（纯设置不触发 turn；notification-only 可规划）。 */
  private static boolean hasInputDemand(List<ThreadCommand> consumedCommands) {
    for (ThreadCommand command : consumedCommands) {
      ThreadCommandType type = command.type();
      if (type.isMessage() || type.isNotification()) {
        return true;
      }
    }
    return false;
  }
}
