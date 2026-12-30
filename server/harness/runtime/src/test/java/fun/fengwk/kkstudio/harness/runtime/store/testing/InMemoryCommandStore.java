package fun.fengwk.kkstudio.harness.runtime.store.testing;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.command.CommandKeyKind;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.IdentityPayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.CommandStore;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Command 聚合原语：只能以 QUEUED 插入，生命周期只能 QUEUED-&gt;APPLIED / CANCELLED 或 terminal exact-idempotent。
 *
 * <p>锁序 Thread -&gt; commands：读取 mailbox、插入与更新都要求目标 Thread 已锁定；COMMAND 的树锁例外只对同一执行树生效。
 */
final class InMemoryCommandStore implements CommandStore {

  private final InMemoryHarnessTransaction tx;
  private final InMemoryState state;

  InMemoryCommandStore(InMemoryHarnessTransaction tx) {
    this.tx = tx;
    this.state = tx.state();
  }

  @Override
  public Optional<ThreadCommand> findByIdempotencyKey(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {
    tx.checkOpen();
    Objects.requireNonNull(keyKind, "keyKind");
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    for (ThreadCommand command : state.commands.values()) {
      if (command.threadId().equals(threadId)
          && command.keyKind() == keyKind
          && command.idempotencyKey().equals(idempotencyKey)) {
        return Optional.of(command);
      }
    }
    return Optional.empty();
  }

  @Override
  public Optional<ThreadCommand> find(Long threadId, long sequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    for (ThreadCommand command : state.commands.values()) {
      if (command.threadId().equals(threadId) && command.sequence() == sequence) {
        return Optional.of(command);
      }
    }
    return Optional.empty();
  }

  @Override
  public List<ThreadCommand> loadQueued(Long threadId) {
    tx.checkOpen();
    // 锁序 Thread -> commands：先锁 Thread 才能读它的 mailbox。
    tx.locks().requireLocked(InMemoryHarnessLocks.LockKey.thread(threadId));
    tx.locks().requireCanLockRank(InMemoryHarnessLocks.LockRank.COMMAND, threadId);
    List<ThreadCommand> queued = listQueued(threadId);
    for (ThreadCommand command : queued) {
      tx.locks().lock(InMemoryHarnessLocks.LockKey.command(command.threadId(), command.sequence()));
    }
    return queued;
  }

  @Override
  public List<ThreadCommand> listQueued(Long threadId) {
    tx.checkOpen();
    return state.commands.values().stream()
        .filter(
            command ->
                command.threadId().equals(threadId) && command.state() == ThreadCommandState.QUEUED)
        .sorted(Comparator.comparingLong(ThreadCommand::sequence))
        .toList();
  }

  @Override
  public List<ThreadCommand> loadAppliedNotificationsAfter(Long threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return state.commands.values().stream()
        .filter(
            command ->
                command.threadId().equals(threadId)
                    && command.sequence() > afterSequence
                    && command.state() == ThreadCommandState.APPLIED
                    && command.type().isNotification())
        .sorted(Comparator.comparingLong(ThreadCommand::sequence))
        .toList();
  }

  @Override
  public boolean hasAppliedNotificationAfter(Long threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    var thread = tx.threads().find(threadId).orElse(null);
    if (thread == null) {
      return false;
    }
    for (ThreadCommand command : state.commands.values()) {
      if (command.threadId().equals(threadId)
          && command.sequence() > afterSequence
          && command.state() == ThreadCommandState.APPLIED
          && command.type().isNotification()) {
        Entry applied = tx.requireExistingEntry(command.appliedEntryId());
        if (applied.payload() instanceof NotificationPayload notification
            && thread.kind().wakesModelFor(notification)) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public List<ThreadCommand> loadCancelledByRequest(Long threadId, UUID stopRequestId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    return state.commands.values().stream()
        .filter(
            command ->
                command.threadId().equals(threadId)
                    && stopRequestId.equals(command.stopRequestId()))
        .sorted(Comparator.comparingLong(ThreadCommand::sequence))
        .toList();
  }

  @Override
  public void insert(List<ThreadCommand> commands) {
    tx.checkOpen();
    InMemoryHarnessLocks locks = tx.locks();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream().sorted(InMemoryHarnessLocks.COMMAND_LOCK_ORDER).toList();
    Set<CommandSequenceKey> sequences = new HashSet<>();
    Set<CommandIdempotencyKey> idempotencyKeys = new HashSet<>();
    for (ThreadCommand command : copied) {
      MillisecondTime.requireMillisecondPrecision(command.cancelledAt());
      MillisecondTime.requireMillisecondPrecision(command.createdAt());
      if (!sequences.add(new CommandSequenceKey(command.threadId(), command.sequence()))) {
        throw new IllegalArgumentException(
            "duplicate command sequence "
                + command.sequence()
                + " on thread "
                + command.threadId());
      }
      if (!idempotencyKeys.add(
          new CommandIdempotencyKey(
              command.threadId(), command.keyKind(), command.idempotencyKey()))) {
        throw new IllegalArgumentException(
            "duplicate idempotencyKey "
                + command.idempotencyKey()
                + " on thread "
                + command.threadId());
      }
      if (command.state() != ThreadCommandState.QUEUED) {
        throw new IllegalArgumentException("inserted commands must be QUEUED");
      }
      if (!state.threads.containsKey(command.threadId())) {
        throw new IllegalArgumentException("thread " + command.threadId() + " does not exist");
      }
      // 锁序 Thread -> commands：enqueue 必须先锁定目标 Thread，且 COMMAND 的树锁例外只对同一执行树生效。
      locks.requireLocked(InMemoryHarnessLocks.LockKey.thread(command.threadId()));
      locks.requireCanLockRank(InMemoryHarnessLocks.LockRank.COMMAND, command.threadId());
      requireUniqueCommandKey(command);
    }
    for (ThreadCommand command : copied) {
      state.commands.put(
          new InMemoryState.CommandKey(command.threadId(), command.sequence()), command);
      locks.lock(InMemoryHarnessLocks.LockKey.command(command.threadId(), command.sequence()));
    }
  }

  private void requireUniqueCommandKey(ThreadCommand command) {
    for (ThreadCommand existing : state.commands.values()) {
      if (existing.threadId().equals(command.threadId())
          && existing.sequence() == command.sequence()) {
        throw new IllegalArgumentException(
            "command sequence "
                + command.sequence()
                + " already used on thread "
                + command.threadId());
      }
      if (existing.threadId().equals(command.threadId())
          && existing.keyKind() == command.keyKind()
          && existing.idempotencyKey().equals(command.idempotencyKey())) {
        throw new IllegalArgumentException(
            "idempotencyKey "
                + command.idempotencyKey()
                + " already used on thread "
                + command.threadId());
      }
    }
  }

  @Override
  public void update(List<ThreadCommand> commands) {
    tx.checkOpen();
    InMemoryHarnessLocks locks = tx.locks();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream()
            .distinct()
            .sorted(InMemoryHarnessLocks.COMMAND_LOCK_ORDER)
            .toList();
    ThreadCommand previous = null;
    for (ThreadCommand command : copied) {
      if (previous != null
          && InMemoryHarnessLocks.COMMAND_LOCK_ORDER.compare(previous, command) == 0) {
        throw new IllegalArgumentException("conflicting updates for the same command");
      }
      previous = command;
      MillisecondTime.requireMillisecondPrecision(command.cancelledAt());
      MillisecondTime.requireMillisecondPrecision(command.createdAt());
      ThreadCommand stored =
          state.commands.get(new InMemoryState.CommandKey(command.threadId(), command.sequence()));
      if (stored == null) {
        throw new IllegalArgumentException(
            "command " + command.threadId() + "/" + command.sequence() + " does not exist");
      }
      locks.requireLocked(
          InMemoryHarnessLocks.LockKey.command(command.threadId(), command.sequence()));
      requireSameCommandIdentity(stored, command);
      // 锁序 Thread -> commands：harvest / stop 更新 mailbox 前必须先锁定相关 Thread；身份检查先行，
      // 伪造身份的 update 仍以 IllegalArgumentException 拒绝。
      locks.requireLocked(InMemoryHarnessLocks.LockKey.thread(command.threadId()));
      requireValidCommandLifecycle(stored, command);
      requireValidAppliedEntry(stored, command);
    }
    for (ThreadCommand command : copied) {
      state.commands.put(
          new InMemoryState.CommandKey(command.threadId(), command.sequence()), command);
    }
  }

  /**
   * appliedEntryId（若有）必须与命令类型精确匹配：NOTIFICATION 必须引用自身四字段完全一致的 NOTIFICATION Entry；其它命令必须引用本 Thread
   * 拥有的 TURN_START Entry（不得借用同 Session 的任意 Entry）。
   */
  private void requireValidAppliedEntry(ThreadCommand stored, ThreadCommand command) {
    Long appliedEntryId = command.appliedEntryId();
    if (appliedEntryId == null || stored.appliedEntryId() != null) {
      return;
    }
    Entry applied = tx.requireExistingEntry(appliedEntryId);
    ThreadState thread = state.threads.get(command.threadId());
    if (thread == null) {
      throw new IllegalArgumentException("thread " + command.threadId() + " does not exist");
    }
    if (!applied.sessionId().equals(thread.sessionId())) {
      throw new IllegalArgumentException("consumed entry must be in the command thread's session");
    }
    if (command.type().isNotification()) {
      if (!(applied.payload() instanceof NotificationPayload notification)
          || !(stored.payload() instanceof NotificationCommandPayload submitted)) {
        throw new IllegalArgumentException(
            "NOTIFICATION command must apply its own NOTIFICATION entry");
      }
      if (!notification.equals(submitted.notification())) {
        throw new IllegalArgumentException(
            "NOTIFICATION applied entry must match the command payload");
      }
      return;
    }
    if (!(applied.payload() instanceof IdentityPayload turnStartPayload)
        || !command.threadId().equals(turnStartPayload.ownerThreadId())) {
      throw new IllegalArgumentException(
          "appliedEntryId must reference a TURN_START or native launch/terminal entry owned by the command thread");
    }
  }

  /**
   * QUEUED 只能推进为 APPLIED / CANCELLED；terminal 行只接受 exact-idempotent 重放（相同 marker），禁止
   * terminal-&gt;QUEUED、APPLIED&lt;-&gt;CANCELLED 或 terminal marker 改变。
   */
  private static void requireValidCommandLifecycle(ThreadCommand stored, ThreadCommand command) {
    if (stored.appliedEntryId() != null || stored.cancelledAt() != null) {
      if (!Objects.equals(stored.appliedEntryId(), command.appliedEntryId())
          || !Objects.equals(stored.stopRequestId(), command.stopRequestId())
          || !Objects.equals(stored.cancelledAt(), command.cancelledAt())) {
        throw new IllegalArgumentException(
            "terminal commands must be updated exactly idempotently");
      }
      return;
    }
    boolean consumed = command.appliedEntryId() != null;
    boolean cancelled = command.cancelledAt() != null;
    if (consumed == cancelled) {
      // 两者都缺失：QUEUED -> QUEUED；两者都存在时已被 record contract 直接拒绝。
      throw new IllegalArgumentException(
          "queued commands may only transition to APPLIED or CANCELLED");
    }
  }

  private static void requireSameCommandIdentity(ThreadCommand stored, ThreadCommand command) {
    if (!stored.threadId().equals(command.threadId())
        || stored.type() != command.type()
        || (command.appliedEntryId() == null
            && !Objects.equals(stored.payload(), command.payload()))
        || stored.keyKind() != command.keyKind()
        || !stored.idempotencyKey().equals(command.idempotencyKey())
        || !stored.requestHash().equals(command.requestHash())
        || stored.sequence() != command.sequence()
        || !stored.createdAt().equals(command.createdAt())
        || !Objects.equals(stored.submittedBy(), command.submittedBy())) {
      throw new IllegalArgumentException(
          "command identity (thread/payload/keyKind/idempotencyKey/requestHash/sequence/createdAt) must not change");
    }
  }

  private record CommandSequenceKey(Long threadId, long sequence) {}

  private record CommandIdempotencyKey(
      Long threadId, CommandKeyKind keyKind, UUID idempotencyKey) {}
}
