package fun.fengwk.kkstudio.platform.harness.store;

import fun.fengwk.kkstudio.common.time.MillisecondTime;
import fun.fengwk.kkstudio.harness.api.command.NotificationCommandPayload;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommand;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandState;
import fun.fengwk.kkstudio.harness.api.command.ThreadCommandType;
import fun.fengwk.kkstudio.harness.api.command.UserMessageCommandPayload;
import fun.fengwk.kkstudio.harness.api.history.Entry;
import fun.fengwk.kkstudio.harness.api.history.MessagePayload;
import fun.fengwk.kkstudio.harness.api.history.NotificationPayload;
import fun.fengwk.kkstudio.harness.api.history.SettingsPayload;
import fun.fengwk.kkstudio.harness.api.history.TurnStartPayload;
import fun.fengwk.kkstudio.harness.api.thread.ThreadState;
import fun.fengwk.kkstudio.harness.spi.store.CommandStore;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockKey;
import fun.fengwk.kkstudio.platform.harness.store.PostgresqlHarnessTransaction.LockRank;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** ThreadCommand 聚合的 PostgreSQL 实现。 */
final class PostgresqlCommandStore implements CommandStore {

  private static final String QUEUED_SQL =
      """
      select *
      from harness_thread_command
      where thread_id = ?
        and applied_entry_id is null
        and cancelled_at is null
      order by sequence
      """;

  private final PostgresqlHarnessTransaction tx;

  private record CommandSequenceKey(UUID threadId, long sequence) {}

  private record CommandIdempotencyKey(UUID threadId, UUID idempotencyKey) {}

  PostgresqlCommandStore(PostgresqlHarnessTransaction tx) {
    this.tx = tx;
  }

  @Override
  public Optional<ThreadCommand> findByIdempotencyKey(UUID threadId, UUID idempotencyKey) {
    tx.checkOpen();
    Objects.requireNonNull(idempotencyKey, "idempotencyKey");
    return tx.queryOne(
        """
        select *
        from harness_thread_command
        where thread_id = ? and idempotency_key = ?
        """,
        PostgresqlHarnessRows.COMMAND,
        threadId,
        idempotencyKey);
  }

  @Override
  public List<ThreadCommand> loadQueued(UUID threadId) {
    tx.checkOpen();
    tx.requireLocked(LockKey.thread(threadId));
    tx.requireCanLockRank(LockRank.COMMAND, threadId);
    List<ThreadCommand> commands =
        tx.queryList(QUEUED_SQL + "for update", PostgresqlHarnessRows.COMMAND, threadId);
    for (ThreadCommand command : commands) {
      tx.lockResource(LockKey.command(command.threadId(), command.sequence()));
    }
    return commands;
  }

  @Override
  public List<ThreadCommand> listQueued(UUID threadId) {
    tx.checkOpen();
    return tx.queryList(QUEUED_SQL, PostgresqlHarnessRows.COMMAND, threadId);
  }

  @Override
  public List<ThreadCommand> loadAppliedNotificationsAfter(UUID threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryList(
        """
        select *
        from harness_thread_command
        where thread_id = ? and sequence > ?
          and kind = 'NOTIFICATION' and applied_entry_id is not null
        order by sequence
        """,
        PostgresqlHarnessRows.COMMAND,
        threadId,
        afterSequence);
  }

  @Override
  public boolean hasAppliedNotificationAfter(UUID threadId, long afterSequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Boolean found =
        tx.queryForObject(
            """
            select exists(
              select 1
              from harness_thread_command
              where thread_id = ? and sequence > ?
                and kind = 'NOTIFICATION' and applied_entry_id is not null
            )
            """,
            Boolean.class,
            threadId,
            afterSequence);
    return Boolean.TRUE.equals(found);
  }

  @Override
  public List<ThreadCommand> loadCancelledByRequest(UUID threadId, UUID stopRequestId) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    Objects.requireNonNull(stopRequestId, "stopRequestId");
    return tx.queryList(
        """
        select *
        from harness_thread_command
        where thread_id = ? and stop_request_id = ?
        order by sequence
        """,
        PostgresqlHarnessRows.COMMAND,
        threadId,
        stopRequestId);
  }

  @Override
  public void insert(List<ThreadCommand> commands) {
    tx.checkOpen();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream()
            .sorted(PostgresqlHarnessTransaction.COMMAND_LOCK_ORDER)
            .toList();
    Set<CommandSequenceKey> sequences = new HashSet<>();
    Set<CommandIdempotencyKey> keys = new HashSet<>();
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
      if (!keys.add(new CommandIdempotencyKey(command.threadId(), command.idempotencyKey()))) {
        throw new IllegalArgumentException(
            "duplicate idempotencyKey "
                + command.idempotencyKey()
                + " on thread "
                + command.threadId());
      }
      if (command.state() != ThreadCommandState.QUEUED) {
        throw new IllegalArgumentException("inserted commands must be QUEUED");
      }
      if (tx.threads().find(command.threadId()).isEmpty()) {
        throw new IllegalArgumentException("thread " + command.threadId() + " does not exist");
      }
      // 锁序 Thread -> commands：enqueue 必须先锁定目标 Thread，且 COMMAND 的树锁例外只对同一执行树生效。
      tx.requireLocked(LockKey.thread(command.threadId()));
      tx.requireCanLockRank(LockRank.COMMAND, command.threadId());
      requireUniqueCommandKey(command);
    }
    for (ThreadCommand command : copied) {
      tx.updateJdbc(
          """
          insert into harness_thread_command (
              thread_id, sequence, kind, payload, idempotency_key,
              request_hash, applied_entry_id, stop_request_id,
              cancelled_at, created_at, submitted_by_user_id
          ) values (?, ?, ?, cast(? as jsonb), ?, ?, ?, ?, ?, ?, ?)
          """,
          command.threadId(),
          command.sequence(),
          command.type().name(),
          PostgresqlHarnessRows.COMMAND_PAYLOADS.encode(command.payload()),
          command.idempotencyKey(),
          command.requestHash(),
          command.appliedEntryId(),
          command.stopRequestId(),
          PostgresqlHarnessRows.timestamp(command.cancelledAt()),
          PostgresqlHarnessRows.timestamp(command.createdAt()),
          command.submittedBy());
      tx.lockResource(LockKey.command(command.threadId(), command.sequence()));
    }
  }

  @Override
  public void update(List<ThreadCommand> commands) {
    tx.checkOpen();
    List<ThreadCommand> copied =
        List.copyOf(commands).stream()
            .sorted(PostgresqlHarnessTransaction.COMMAND_LOCK_ORDER)
            .toList();
    for (ThreadCommand command : copied) {
      MillisecondTime.requireMillisecondPrecision(command.cancelledAt());
      MillisecondTime.requireMillisecondPrecision(command.createdAt());
      ThreadCommand stored =
          tx.commands()
              .find(command.threadId(), command.sequence())
              .orElseThrow(
                  () ->
                      new IllegalArgumentException(
                          "command "
                              + command.threadId()
                              + "/"
                              + command.sequence()
                              + " does not exist"));
      tx.requireLocked(LockKey.command(command.threadId(), command.sequence()));
      requireSameCommandIdentity(stored, command);
      tx.requireLocked(LockKey.thread(command.threadId()));
      requireValidCommandLifecycle(stored, command);
      requireValidAppliedEntry(command);
    }
    for (ThreadCommand command : copied) {
      int updated =
          tx.updateJdbc(
              """
              update harness_thread_command
              set updated_at = current_timestamp, applied_entry_id = ?, stop_request_id = ?, cancelled_at = ?
              where thread_id = ? and sequence = ?
              """,
              command.appliedEntryId(),
              command.stopRequestId(),
              PostgresqlHarnessRows.timestamp(command.cancelledAt()),
              command.threadId(),
              command.sequence());
      tx.requireSingleUpdate(updated, "command", command.threadId() + "/" + command.sequence());
    }
  }

  @Override
  public Optional<ThreadCommand> find(UUID threadId, long sequence) {
    tx.checkOpen();
    Objects.requireNonNull(threadId, "threadId");
    return tx.queryOne(
        "select * from harness_thread_command where thread_id = ? and sequence = ?",
        PostgresqlHarnessRows.COMMAND,
        threadId,
        sequence);
  }

  private void requireUniqueCommandKey(ThreadCommand command) {
    Boolean sequenceExists =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_thread_command
                where thread_id = ? and sequence = ?
            )
            """,
            Boolean.class,
            command.threadId(),
            command.sequence());
    if (Boolean.TRUE.equals(sequenceExists)) {
      throw new IllegalArgumentException(
          "command sequence "
              + command.sequence()
              + " already used on thread "
              + command.threadId());
    }
    Boolean clientExists =
        tx.queryForObject(
            """
            select exists (
                select 1
                from harness_thread_command
                where thread_id = ? and idempotency_key = ?
            )
            """,
            Boolean.class,
            command.threadId(),
            command.idempotencyKey());
    if (Boolean.TRUE.equals(clientExists)) {
      throw new IllegalArgumentException(
          "idempotencyKey "
              + command.idempotencyKey()
              + " already used on thread "
              + command.threadId());
    }
  }

  /**
   * {@code appliedEntryId}（若有）必须与命令类型精确匹配：{@code NOTIFICATION} 必须引用自身四字段完全一致的 NOTIFICATION
   * Entry；standalone 分支设置命令（SET_EXECUTION）可以引用本 Thread 拥有的 SETTINGS 快照 Entry；其它命令 必须引用本 Thread 拥有的
   * TURN_START Entry；本地追加用户输入也可引用所属步骤内内容相同的 MESSAGE（不得借用同 Session 的任意 Entry）。
   */
  private void requireValidAppliedEntry(ThreadCommand command) {
    UUID appliedEntryId = command.appliedEntryId();
    if (appliedEntryId == null) {
      return;
    }
    Entry applied = tx.requireExistingEntry(appliedEntryId);
    ThreadState thread =
        tx.threads()
            .find(command.threadId())
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "thread " + command.threadId() + " does not exist"));
    if (!applied.sessionId().equals(thread.sessionId())) {
      throw new IllegalArgumentException("applied entry must be in the command thread's session");
    }
    if (command.type().isNotification()) {
      if (!(applied.payload() instanceof NotificationPayload notification)
          || !(command.payload() instanceof NotificationCommandPayload submitted)) {
        throw new IllegalArgumentException(
            "NOTIFICATION command must apply its own NOTIFICATION entry");
      }
      if (!notification.notificationId().equals(submitted.notificationId())
          || notification.kind() != submitted.kind()
          || !notification.sourceThreadId().equals(submitted.sourceThreadId())
          || !notification.message().equals(submitted.message())) {
        throw new IllegalArgumentException(
            "NOTIFICATION applied entry must match the command payload");
      }
      return;
    }
    if (command.payload() instanceof UserMessageCommandPayload input
        && applied.payload() instanceof MessagePayload message
        && input.message().equals(message.message())) {
      var open = tx.entries().loadCurrent(applied.id()).openTurnStartEntry();
      if (open != null
          && command.threadId().equals(((TurnStartPayload) open.payload()).ownerThreadId())) {
        return;
      }
    }
    if (isBranchSettingCommand(command.type())
        && applied.payload() instanceof SettingsPayload settings
        && command.threadId().equals(settings.ownerThreadId())) {
      return;
    }
    if (!(applied.payload() instanceof TurnStartPayload turnStart)
        || !command.threadId().equals(turnStart.ownerThreadId())) {
      throw new IllegalArgumentException(
          "applied entry must be a TURN_START or SETTINGS entry owned by the command thread");
    }
  }

  private static boolean isBranchSettingCommand(ThreadCommandType type) {
    return type == ThreadCommandType.SET_EXECUTION;
  }

  private static void requireValidCommandLifecycle(ThreadCommand stored, ThreadCommand command) {
    if (stored.appliedEntryId() != null || stored.cancelledAt() != null) {
      if (!Objects.equals(stored.appliedEntryId(), command.appliedEntryId())
          || !Objects.equals(stored.cancelledAt(), command.cancelledAt())) {
        throw new IllegalArgumentException(
            "terminal commands must be updated exactly idempotently");
      }
      return;
    }
    boolean applied = command.appliedEntryId() != null;
    boolean cancelled = command.cancelledAt() != null;
    if (applied == cancelled) {
      throw new IllegalArgumentException(
          "queued commands may only transition to APPLIED or CANCELLED");
    }
  }

  private static void requireSameCommandIdentity(ThreadCommand stored, ThreadCommand command) {
    if (!stored.threadId().equals(command.threadId())
        || !stored.payload().equals(command.payload())
        || !stored.idempotencyKey().equals(command.idempotencyKey())
        || !stored.requestHash().equals(command.requestHash())
        || stored.sequence() != command.sequence()
        || !stored.createdAt().equals(command.createdAt())
        || !Objects.equals(stored.submittedBy(), command.submittedBy())) {
      throw new IllegalArgumentException(
          "command identity (thread/payload/idempotencyKey/requestHash/sequence/createdAt/submittedBy) must not change");
    }
  }
}
